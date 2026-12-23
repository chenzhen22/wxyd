package com.cyz.wbgateway;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import com.cyz.wbgateway.pool.WbPoolCredential;
import okhttp3.MediaType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * WorkBuddy 上游客户端（dsh-claude-gateway 的 Java 移植）。
 * <p>
 * 凭据来自 com.cyz.wbgateway.pool.WbAccountPool（纯 Java 解密桌面 App auth 文件，
 * 多账号自动容错；dsh-xdpool 的 Java 移植），本类只做上游 HTTP（chat SSE / 目录 / 令牌刷新 / 积分）。
 * 协议细节照 dsh-workbuddy-connect 0.7.x 与 dsh-xdpool 逆向对齐，WorkBuddy 更新可能需要随之调整。
 */
@Component
@Slf4j
public class WbWorkBuddyClient {

    private static final String CN_CHAT_BASE = "https://copilot.tencent.com";
    private static final String CN_BILLING_BASE = "https://www.codebuddy.cn";
    /** CLI 形态 UA（模型目录用，目录按客户端身份分家，不能换成 App 形态） */
    private static final String CATALOG_UA = "CLI/2.63.2 CodeBuddy/2.63.2";
    /** 客户端标识对齐 opencode-workbuddy-auth@0.2.81（xdpool 3.5.8）：国内 / 国际分家 */
    private static final String CLIENT_UA_CN = "WorkBuddy/5.13.2 WorkBuddy/5.13.2 CLI/2.185.0";
    private static final String CLIENT_UA_GLOBAL = "WorkBuddy/5.12.5 workbuddy-ai/5.12.5 CLI/2.181.0";
    private static final String IDE_VERSION_CN = "5.13.2";
    private static final String IDE_VERSION_GLOBAL = "5.12.5";
    /** 429 重置时刻最多信任 7 天，超出视为误读，退回短冷却 */
    private static final long MAX_TRUSTED_RESET_HORIZON_MS = 7L * 24 * 3600 * 1000L;
    /** 上游风控业务码：HTTP 400/403/200 JSON 信封下也判为账号级风控 */
    private static final String[] RISK_BLOCK_CODES = {"11140", "11141"};
    /** 插件 0.7.x 内置兜底目录（实时目录拉不到时使用）；免费模型以实时目录为准 */
    private static final String[] FALLBACK_MODELS = {
            "hy4-preview", "hy3", "hy3-x", "deepseek-v4.1-flash", "glm-5.3", "glm-5.3-flash",
            "glm-5.2", "glm-5.1", "glm-5v-turbo", "minimax-m3", "minimax-m2.7", "kimi-k3-1",
            "kimi-k2.8-preview", "kimi-k2.7", "kimi-k2.6", "deepseek-v4-pro"
    };
    private static final String[] FALLBACK_FREE_MODELS = {"hy3"};

    /** 积分不足类标记（含中文），照插件 HARD_CREDIT_MARKERS */
    private static final String[] HARD_CREDIT_MARKERS = {
            "insufficient credit", "no credit", "credit exhausted", "credits exhausted",
            "out of credit", "quota exceeded", "quota exhaust", "payment required",
            "credit not enough", "not enough credit",
            "积分不足", "额度不足", "余额不足", "积分用完", "额度用尽", "没有积分"
    };
    /** 会话失效标记：命中说明桌面登录态被上游判死，需重新桥接取新令牌（xdpool 3.5.8 补 invalid_grant/invalid_token） */
    private static final String[] SESSION_DEAD_MARKERS = {
            "Offline user session not found", "12153", "invalid_grant", "invalid_token"
    };
    /** 积分耗尽的稳定业务码（照 xdpool HARD_CREDIT_CODES）：上游改文案不改码，先匹配码再匹配文案 */
    private static final String[] HARD_CREDIT_CODES = {"14018", "14003"};
    @Value("${wxyd.wbgateway.client-version:5.13.2}")
    private String clientVersion;

    @Value("${wxyd.wbgateway.chat-timeout-seconds:300}")
    private int chatTimeoutSeconds;

    @Value("${wxyd.wbgateway.default-model:glm-5.3}")
    private String defaultModel;

    @Resource
    private com.cyz.wbgateway.pool.WbAccountPool accountPool;

    private OkHttpClient http;

    // ---- 凭据缓存（TTL）与模型目录缓存 ----
    /** accountId -> 积分（10 分钟/号缓存） */
    private final Map<String, CreditsInfo> creditsCache = new java.util.concurrent.ConcurrentHashMap<>();

    private final Object modelLock = new Object();
    private WbModelCatalog cachedModels;
    private long cachedModelsAt;

    private final Object statusLock = new Object();
    private Map<String, Object> cachedStatus;
    private long cachedStatusAt;

    @PostConstruct
    public void init() {
        OkHttpClient.Builder b = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .readTimeout(chatTimeoutSeconds, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true);
        http = b.build();
    }

    /* ==================== 凭据（多账号池） ==================== */

    /**
     * 选一个可用账号并返回；令牌临期（<60s）自动刷新。
     * 刷新失败抛 WbUpstreamException(session_dead)，由调用方决定换号。
     */
    public com.cyz.wbgateway.pool.WbPoolAccount acquireAccount(String model) {
        accountPool.scanIfNeeded();
        com.cyz.wbgateway.pool.WbPoolAccount acc = accountPool.pick(model, null);
        WbPoolCredential c = acc.getCredential();
        long now = System.currentTimeMillis();
        boolean expiring = c.getExpiresAtMs() <= 0 || c.getExpiresAtMs() < now + 60_000L;
        if (expiring && c.getRefreshToken() != null && !c.getRefreshToken().isEmpty()) {
            try {
                refreshAccount(acc.getId());
            } catch (WbUpstreamException re) {
                // 预刷新失败：这个号判死换下一个，别让一个临期号把整条链路堵死（下一号可能压根不用刷新）
                accountPool.onCredentialDead(acc.getId(), re.getMessage());
                acc = accountPool.pick(model, null);
            }
        }
        return acc;
    }

    /** 调上游刷新端点换新令牌（xdpool 3.5.8 refreshToken 的 Java 版）：跨进程租约 + 撤销终态 + 落盘 */
    public void refreshAccount(String accountId) {
        com.cyz.wbgateway.pool.WbPoolAccount acc = accountPool.get(accountId);
        if (acc == null) throw new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 0, "account gone: " + accountId);
        if (accountPool.isRevoked(accountId)) {
            throw new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 0, "refreshToken 已被上游撤销（需重新登录）");
        }
        try (com.cyz.wbgateway.pool.WbAccountPool.RefreshLease lease = accountPool.tryRefreshLease()) {
            if (lease == null) {
                throw new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0, "刷新租约被其它进程占用（稍后重试）");
            }
            // 租约内重读 store：别的进程已轮换就直接采用，不再重复消费同一枚 refreshToken
            if (accountPool.adoptStoredRotation(accountId)) return;
            if (accountPool.isRevoked(accountId)) {
                throw new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 0, "refreshToken 已被上游撤销（需重新登录）");
            }
            acc = accountPool.get(accountId);
            if (acc == null) throw new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 0, "account gone: " + accountId);
            WbPoolCredential c = acc.getCredential();
            if (c.getRefreshToken() == null || c.getRefreshToken().isEmpty()) {
                throw new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 0, "no refresh token（需在桌面 App 重新登录）");
            }
            WbCredential wb = c.toWbCredential();
            try {
                Request req = new Request.Builder()
                        .url(chatBase(wb) + "/v2/plugin/auth/token/refresh")
                        .header("Authorization", "Bearer " + c.getAccessToken())
                        .header("Accept", "application/json")
                        .header("X-Refresh-Token", c.getRefreshToken())
                        .header("X-Auth-Refresh-Source", "plugin")
                        .header("X-Requested-With", "XMLHttpRequest")
                        .header("Origin", originReferer(wb))
                        .header("Referer", originReferer(wb) + "/")
                        .header("User-Agent", chatUserAgent(wb))
                        .header(c.getUid() == null || c.getUid().isEmpty() ? "X-No-User-Id" : "X-User-Id",
                                c.getUid() == null || c.getUid().isEmpty() ? "1" : c.getUid())
                        .header(c.getEnterpriseId() == null || c.getEnterpriseId().isEmpty() ? "X-No-Enterprise-Id" : "X-Enterprise-Id",
                                c.getEnterpriseId() == null || c.getEnterpriseId().isEmpty() ? "1" : c.getEnterpriseId())
                        .header(c.getDomain() == null || c.getDomain().isEmpty() ? "X-No-Department-Info" : "X-Domain",
                                c.getDomain() == null || c.getDomain().isEmpty() ? "1" : c.getDomain())
                        .header("X-IDE-Type", "WorkBuddy")
                        .header("X-IDE-Name", "WorkBuddy")
                        .header("X-IDE-Version", ideVersion(wb))
                        .header("X-Product", "SaaS")
                        .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), new byte[0]))
                        .build();
                try (Response resp = http.newCall(req).execute()) {
                    int status = resp.code();
                    String text = resp.body() == null ? "" : resp.body().string();
                    JSONObject envelope = null;
                    try { envelope = JSON.parseObject(text); } catch (Exception ignore) {}
                    int bizCode = envelope == null ? 0 : envelope.getIntValue("code");
                    String msg = envelope == null ? text : envelope.getString("msg");
                    if (!resp.isSuccessful() || bizCode != 0) {
                        // 只有明确撤销信号才记终态；网络错/429/5xx 绝不给账号判死
                        if (isRevokedRefresh(status, text, msg)) {
                            accountPool.onRevoked(accountId, c.getRefreshToken(), excerpt(msg));
                            throw new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, status,
                                    "refreshToken 被上游撤销（需重新登录）：" + excerpt(msg));
                        }
                        throw new WbUpstreamException(classify(status, text), status, excerpt(msg));
                    }
                    JSONObject data = envelope.getJSONObject("data");
                    String access = data == null ? null : data.getString("accessToken");
                    if (access == null || access.isEmpty()) {
                        throw new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 0, "refresh 无 accessToken（需重新登录）");
                    }
                    WbPoolCredential n = new WbPoolCredential();
                    n.setAccessToken(access);
                    n.setRefreshToken(data.getString("refreshToken") != null ? data.getString("refreshToken") : c.getRefreshToken());
                    Integer expiresIn = data == null ? null : data.getInteger("expiresIn");
                    n.setExpiresAtMs(expiresIn != null && expiresIn > 0
                            ? System.currentTimeMillis() + expiresIn * 1000L
                            : (c.getExpiresAtMs() == null ? 0L : c.getExpiresAtMs()));
                    n.setDomain(data != null && data.getString("domain") != null ? data.getString("domain") : c.getDomain());
                    n.setUid(c.getUid());
                    n.setEnterpriseId(c.getEnterpriseId());
                    n.setUin(c.getUin());
                    n.setNickname(c.getNickname());
                    n.setLastRefreshAtMs(System.currentTimeMillis());
                    accountPool.onRefreshed(accountId, n);
                }
            } catch (WbUpstreamException e) {
                throw e;
            } catch (Exception e) {
                throw new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0, "refresh transport error: " + e.getMessage());
            }
        }
    }

    /** 撤销终态只认 refresh 接口的明确信号（12153 / invalid_grant / 401 refresh token revoked） */
    private static boolean isRevokedRefresh(int status, String body, String msg) {
        if (status == 429 || status >= 500 || status == 0) return false;
        String all = (body == null ? "" : body) + " " + (msg == null ? "" : msg);
        if (hasCode(all, "12153")) return true;
        String lower = all.toLowerCase();
        if ((status == 400 || status == 401 || status == 403) && lower.contains("invalid_grant")) return true;
        return status == 401 && lower.contains("refresh token revoked");
    }

    /** 池概览：每账号登录态/积分/冷却（积分 10 分钟/号缓存，整体 60s 缓存） */
    public Map<String, Object> bridgeStatus() {
        synchronized (statusLock) {
            long now = System.currentTimeMillis();
            if (cachedStatus != null && now - cachedStatusAt < 60_000L) return cachedStatus;
            accountPool.scanIfNeeded();
            List<Map<String, Object>> rows = accountPool.statusRows();
            long healthy = 0;
            for (Map<String, Object> row : rows) {
                String id = String.valueOf(row.get("id"));
                CreditsInfo ci = creditsFor(id);
                row.put("credits", ci.value);
                row.put("creditsError", ci.error);
                boolean alive = !Boolean.FALSE.equals(row.get("enabled"))
                        && row.get("cooldownUntilMs") == null && row.get("credentialDeadUntilMs") == null;
                if (alive) healthy++;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("poolSize", rows.size());
            m.put("healthy", healthy);
            m.put("accounts", rows);
            m.put("skipped", accountPool.skipped());
            m.put("modelsSource", cachedModels != null ? cachedModels.source : null);
            cachedStatus = m;
            cachedStatusAt = now;
            return m;
        }
    }

    /** 单账号积分查询（xdpool fetchCredits 的 Java 版）：401 会先刷新令牌重试一次 */
    private CreditsInfo creditsFor(String accountId) {
        long now = System.currentTimeMillis();
        CreditsInfo cached = creditsCache.get(accountId);
        if (cached != null && now - cached.at < 600_000L) return cached;
        CreditsInfo ci = new CreditsInfo();
        try {
            ci.value = queryCredits(accountId);
        } catch (WbUpstreamException e) {
            if (WbUpstreamException.KIND_SESSION_DEAD.equals(e.getKind())) {
                // 死 token（存量 expires 是假象）：刷新一次再重试；仍失败则账号判死
                try {
                    refreshAccount(accountId);
                    ci.value = queryCredits(accountId);
                } catch (Exception e2) {
                    // 带上刷新失败的具体原因（上游 msg / refresh 无 accessToken 等），便于区分
                    // 「真过期需重新登录」与「上游抖动误判」
                    log.warn("[WBGATEWAY] 账号 {} 积分查询 401 且刷新失败：{}", accountId, e2.getMessage());
                    accountPool.onCredentialDead(accountId, "积分查询 401 且刷新失败：" + e2.getMessage());
                    ci.error = "登录态失效且刷新失败，需在桌面 App 重新登录";
                }
            } else {
                ci.error = brief(e.getMessage());
            }
        } catch (Exception e) {
            ci.error = brief(e.getMessage());
        }
        ci.at = now;
        creditsCache.put(accountId, ci);
        return ci;
    }

    private long queryCredits(String accountId) throws Exception {
        com.cyz.wbgateway.pool.WbPoolAccount acc = accountPool.get(accountId);
        if (acc == null) throw new IllegalStateException("账号不在池内");
        WbCredential cred = acc.getCredential().toWbCredential();
        String fmt = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date());
        String end = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                .format(new java.util.Date(System.currentTimeMillis() + 365L * 101 * 24 * 3600 * 1000));
        JSONObject body = new JSONObject();
        body.put("PageNumber", 1);
        body.put("PageSize", 100);
        body.put("ProductCode", "p_tcaca");
        body.put("Status", new int[]{0, 3});
        body.put("PackageEndTimeRangeBegin", fmt);
        body.put("PackageEndTimeRangeEnd", end);
        Request.Builder rb = new Request.Builder()
                .url(billingBase(cred) + "/v2/billing/meter/get-user-resource")
                .header("Authorization", "Bearer " + cred.getAccessToken())
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), body.toJSONString()));
        if (!cred.getUid().isEmpty()) rb.header("X-User-Id", cred.getUid());
        if (!cred.getEnterpriseId().isEmpty()) {
            rb.header("X-Enterprise-Id", cred.getEnterpriseId());
            rb.header("X-Tenant-Id", cred.getEnterpriseId());
        }
        if (!cred.getDomain().isEmpty()) rb.header("X-Domain", cred.getDomain());
        try (Response resp = http.newCall(rb.build()).execute()) {
            String text = resp.body() == null ? "" : resp.body().string();
            JSONObject envelope = null;
            try {
                envelope = JSON.parseObject(text);
            } catch (Exception parseError) {
                // WAF/网关返回 HTML 等非 JSON：只保留状态码，不透传原文
                throw new WbUpstreamException(classify(resp.code(), text), resp.code(),
                        "HTTP " + resp.code() + " 非 JSON 响应");
            }
            if (!resp.isSuccessful() || envelope == null || envelope.getIntValue("code") != 0) {
                String msg = envelope == null ? "空响应" : envelope.getString("msg");
                throw new WbUpstreamException(classify(resp.code(), text), resp.code(), excerpt(msg));
            }
            JSONObject data = envelope.getJSONObject("data");
            JSONObject resp0 = data == null ? null : data.getJSONObject("Response");
            JSONObject d = resp0 == null ? null : resp0.getJSONObject("Data");
            JSONArray accounts = d == null ? null : d.getJSONArray("Accounts");
            long total = 0;
            if (accounts != null) {
                for (int i = 0; i < accounts.size(); i++) {
                    JSONObject a = accounts.getJSONObject(i);
                    if (a == null) continue;
                    boolean monthly = a.getIntValue("CapacityType") == 4;
                    long remain = monthly ? a.getLongValue("CycleCapacityRemain") : a.getLongValue("CapacityRemain");
                    if (remain < 0) remain = 0;
                    if (!monthly) {
                        long expMs = parseApiDate(a.getString("ExpiredTime"));
                        if (remain <= 0 || (expMs > 0 && expMs <= now())) continue;
                    }
                    total += remain;
                }
            }
            return total;
        }
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    private static long parseApiDate(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").parse(s).getTime();
        } catch (Exception e) {
            try { return Long.parseLong(s.trim()); } catch (Exception ignore) { return 0; }
        }
    }

    private static class CreditsInfo {
        Object value;
        String error;
        long at;
    }

    /* ==================== 模型目录 ==================== */

    /** 实时模型目录（10 分钟缓存），失败退回内置兜底目录，不抛异常 */
    public WbModelCatalog models() {
        synchronized (modelLock) {
            long now = System.currentTimeMillis();
            if (cachedModels != null && now - cachedModelsAt < 600_000L) return cachedModels;
            try {
                WbCredential cred = acquireAccount("catalog").getCredential().toWbCredential();
                Request req = new Request.Builder()
                        .url(chatBase(cred) + "/v3/config")
                        .header("Authorization", "Bearer " + cred.getAccessToken())
                        .header("Accept", "application/json")
                        .header("Origin", originReferer(cred))
                        .header("Referer", originReferer(cred) + "/")
                        .header("User-Agent", CATALOG_UA)
                        .get()
                        .build();
                try (Response resp = http.newCall(req).execute()) {
                    String text = resp.body() == null ? "" : resp.body().string();
                    if (!resp.isSuccessful()) {
                        throw new WbUpstreamException(classify(resp.code(), text), resp.code(), excerpt(text));
                    }
                    JSONObject envelope = JSON.parseObject(text);
                    if (envelope == null || envelope.getIntValue("code") != 0) {
                        String msg = envelope == null ? "空响应" : envelope.getString("msg");
                        throw new WbUpstreamException(classify(resp.code(), msg), resp.code(), excerpt(msg));
                    }
                    WbModelCatalog catalog = WbModelCatalog.parse(envelope.getJSONObject("data"));
                    catalog.source = "live";
                    cachedModels = catalog;
                    cachedModelsAt = System.currentTimeMillis();
                    return catalog;
                }
            } catch (Exception e) {
                log.warn("[WBGATEWAY] 实时模型目录拉取失败，退回兜底目录：{}", e.getMessage());
                WbModelCatalog fallback = new WbModelCatalog();
                fallback.source = "fallback";
                for (String id : FALLBACK_MODELS) {
                    WbModelCatalog.ModelInfo info = new WbModelCatalog.ModelInfo();
                    info.id = id;
                    info.name = id;
                    info.free = false;
                    fallback.models.add(info);
                }
                for (String id : FALLBACK_FREE_MODELS) {
                    WbModelCatalog.ModelInfo info = fallback.byId(id);
                    if (info != null) info.free = true;
                }
                if (cachedModels == null) {
                    cachedModels = fallback;
                    cachedModelsAt = System.currentTimeMillis();
                }
                return fallback;
            }
        }
    }

    /** 清目录缓存（管理端点排查用） */
    public void invalidateModels() {
        synchronized (modelLock) {
            cachedModels = null;
        }
    }

    /* ==================== chat 上游 ==================== */

    /**
     * 发起上游 chat（POST /v2/chat/completions，body 已是 OpenAI 形态 + stream:true）。
     * 成功返回未消费的 Response（调用方负责关闭，body 为 OpenAI 风格 SSE）；
     * 失败抛 {@link WbUpstreamException}。
     */
    public Response chatStream(WbCredential cred, String bodyJson) {
        Request req = new Request.Builder()
                .url(chatBase(cred) + "/v2/chat/completions")
                .header("Authorization", "Bearer " + cred.getAccessToken())
                .header("Accept", "application/json, text/plain, */*")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Origin", originReferer(cred))
                .header("Referer", originReferer(cred) + "/")
                .header("User-Agent", chatUserAgent(cred))
                .header("Content-Type", "application/json")
                .header(cred.getUid().isEmpty() ? "X-No-User-Id" : "X-User-Id",
                        cred.getUid().isEmpty() ? "1" : cred.getUid())
                .header(cred.getEnterpriseId().isEmpty() ? "X-No-Enterprise-Id" : "X-Enterprise-Id",
                        cred.getEnterpriseId().isEmpty() ? "1" : cred.getEnterpriseId())
                .header(cred.getDomain().isEmpty() ? "X-No-Department-Info" : "X-Domain",
                        cred.getDomain().isEmpty() ? "1" : cred.getDomain())
                .header("X-IDE-Type", "WorkBuddy")
                .header("X-IDE-Name", "WorkBuddy")
                .header("X-IDE-Version", ideVersion(cred))
                .header("X-Product", "SaaS")
                .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), bodyJson))
                .build();
        try {
            Response resp = http.newCall(req).execute();
            int code = resp.code();
            if (code >= 200 && code < 300) {
                return inspectSuccessfulAnswer(resp);
            }
            String text = resp.body() == null ? "" : resp.body().string();
            resp.close();
            String kind = classify(code, text);
            if (WbUpstreamException.KIND_SOFT_RATE.equals(kind)) {
                throw rateLimited(kind, code, text, resp.header("Retry-After"));
            }
            throw new WbUpstreamException(kind, code, excerpt(text));
        } catch (WbUpstreamException e) {
            throw e;
        } catch (Exception e) {
            throw new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0, "transport error: " + e.getMessage());
        }
    }

    /** 200 但不带 choices 的 JSON 信封是拒绝（如 11140 风控），不能当成空回答 */
    private static Response inspectSuccessfulAnswer(Response resp) throws java.io.IOException {
        String mime = resp.header("Content-Type");
        mime = mime == null ? "" : mime.split(";")[0].trim().toLowerCase();
        if (!mime.equals("application/json") && !mime.endsWith("+json")) return resp;
        String text = resp.body() == null ? "" : resp.body().string();
        Integer refusal = refusalEnvelopeCode(text);
        if (refusal != null) {
            String kind = classifyEnvelopeCode(refusal);
            if (kind == null) kind = classify(resp.code(), text);
            resp.close();
            throw new WbUpstreamException(kind, resp.code(), excerpt(text));
        }
        return resp.newBuilder()
                .body(ResponseBody.create(MediaType.parse(mime), text))
                .build();
    }

    /** 200 JSON 信封里的非 0 业务码（有 choices 视为正常 completion） */
    private static Integer refusalEnvelopeCode(String text) {
        try {
            JSONObject obj = JSON.parseObject(text);
            if (obj == null || obj.containsKey("choices") && obj.get("choices") != null) return null;
            int c = obj == null ? 0 : obj.getIntValue("code");
            if (c == 0) {
                JSONObject err = obj == null ? null : obj.getJSONObject("error");
                c = err == null ? 0 : err.getIntValue("code");
            }
            return c == 0 ? null : c;
        } catch (Exception ignore) {
            return null;
        }
    }

    /** 429 文案脱敏：不回显上游正文（可能含 Bearer/refresh_token 片段），并给出精确重置等待 */
    private static WbUpstreamException rateLimited(String kind, int status, String body, String retryAfter) {
        Long resetAtMs = parseRateLimitReset(body == null ? "" : body);
        long now = System.currentTimeMillis();
        Long retryAfterMs = parseRetryAfter(retryAfter, now);
        Long waitMs = resetAtMs != null ? resetAtMs - now : retryAfterMs;
        if (waitMs != null && (waitMs <= 0 || waitMs > MAX_TRUSTED_RESET_HORIZON_MS)) waitMs = null;
        String retry = waitMs == null ? "" : ", retry in " + formatRetryIn(waitMs);
        return new WbUpstreamException(kind, status,
                "soft_rate (http " + status + retry + ")", resetAtMs, retryAfterMs);
    }

    private static String formatRetryIn(long ms) {
        long minutes = ms / 60_000L;
        if (minutes < 1) return "~" + Math.max(1, ms / 1000L) + "s";
        if (minutes < 60) return "~" + minutes + "m";
        return "~" + (minutes / 60) + "h";
    }

    /** 解析上游 429 的重置时刻：epoch ms 字段 / 英文 "reset at ... UTC+8" / 中文 "将在 ... UTC+8" */
    public static Long parseRateLimitReset(String body) {
        if (body == null || body.isEmpty()) return null;
        java.util.regex.Matcher epoch = java.util.regex.Pattern
                .compile("\"(?:resetAt|reset_at|resetTime|reset_time)\"\\s*:\\s*(\\d{13})").matcher(body);
        if (epoch.find()) return trustReset(Long.parseLong(epoch.group(1)));
        java.util.regex.Matcher named = java.util.regex.Pattern
                .compile("(?:reset at|将在)\\s*(\\d{4})-(\\d{2})-(\\d{2})[ T](\\d{2}):(\\d{2}):(\\d{2})",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(body);
        if (!named.find()) return null;
        java.util.regex.Matcher off = java.util.regex.Pattern
                .compile("\\b(?:UTC|GMT)\\s*([+-])\\s*(\\d{1,2})(?::?(\\d{2}))?\\b",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(body);
        Integer offsetMinutes = null;
        if (off.find()) {
            int hours = Integer.parseInt(off.group(2));
            int tail = off.group(3) == null ? 0 : Integer.parseInt(off.group(3));
            if (hours > 14 || tail > 59) return null;  // 非法偏移：整句丢弃，不回退本机时区
            offsetMinutes = hours * 60 + tail;
            if ("-".equals(off.group(1))) offsetMinutes = -offsetMinutes;
        }
        java.util.Calendar cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
        cal.clear();
        cal.set(Integer.parseInt(named.group(1)), Integer.parseInt(named.group(2)) - 1,
                Integer.parseInt(named.group(3)), Integer.parseInt(named.group(4)),
                Integer.parseInt(named.group(5)), Integer.parseInt(named.group(6)));
        long instant = cal.getTimeInMillis() - (offsetMinutes == null ? 0 : offsetMinutes * 60_000L);
        if (offsetMinutes == null) {
            // 未标时区：按宿主本地时区解读（与 xdpool Date.parse 一致）
            java.util.Calendar local = java.util.Calendar.getInstance();
            local.clear();
            local.set(Integer.parseInt(named.group(1)), Integer.parseInt(named.group(2)) - 1,
                    Integer.parseInt(named.group(3)), Integer.parseInt(named.group(4)),
                    Integer.parseInt(named.group(5)), Integer.parseInt(named.group(6)));
            instant = local.getTimeInMillis();
        }
        return trustReset(instant);
    }

    private static Long trustReset(long value) {
        if (value <= 0 || value - System.currentTimeMillis() > MAX_TRUSTED_RESET_HORIZON_MS) return null;
        return value;
    }

    /** Retry-After：整秒数或 HTTP-date，7 天上限，0/非法值忽略 */
    public static Long parseRetryAfter(String value, long now) {
        if (value == null || value.trim().isEmpty()) return null;
        String text = value.trim();
        try {
            if (text.matches("\\d+")) {
                long seconds = Long.parseLong(text);
                if (seconds <= 0 || seconds * 1000L > MAX_TRUSTED_RESET_HORIZON_MS) return null;
                return seconds * 1000L;
            }
            java.util.Date d = new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'",
                    java.util.Locale.US).parse(text);
            if (d == null) return null;
            long wait = Math.max(0, d.getTime() - now);
            return wait <= MAX_TRUSTED_RESET_HORIZON_MS ? wait : null;
        } catch (Exception ignore) {
            return null;
        }
    }

    /* ==================== 请求体整理（照插件 prepareChatBody / prepareCnChatBody） ==================== */

    /**
     * 把 OpenAI chat-completions 请求体整理成上游接受的形态：
     * 强制 stream:true、developer→system、摊平 tool_choice，再剥离不支持的 effort 拼写。
     */
    public static String prepareBody(String bodyJson) {
        JSONObject body;
        try {
            body = JSON.parseObject(bodyJson);
        } catch (Exception e) {
            return bodyJson;
        }
        if (body == null) return bodyJson;
        body.put("stream", true);
        normalizeDeveloperRole(body);
        normalizeToolChoice(body);
        dropUnsupportedEffort(body);
        return body.toJSONString();
    }

    private static void normalizeDeveloperRole(JSONObject body) {
        JSONArray messages = body.getJSONArray("messages");
        if (messages == null) return;
        for (int i = 0; i < messages.size(); i++) {
            JSONObject m = messages.getJSONObject(i);
            if (m != null && "developer".equals(m.getString("role"))) m.put("role", "system");
        }
    }

    /** OpenAI tool_choice 拼写 -> 上游字符串形态；none 时连 tools 一起删 */
    private static void normalizeToolChoice(JSONObject body) {
        if (!body.containsKey("tool_choice")) return;
        Object choice = body.get("tool_choice");
        if (choice instanceof String) {
            if (((String) choice).trim().equalsIgnoreCase("none")) {
                body.remove("tool_choice");
                body.remove("tools");
                body.remove("functions");
            }
            return;
        }
        if (choice instanceof JSONObject) {
            JSONObject c = (JSONObject) choice;
            String type = c.getString("type");
            type = type == null ? "" : type.trim().toLowerCase();
            if (type.equals("none")) {
                body.remove("tool_choice");
                body.remove("tools");
                body.remove("functions");
            } else if (type.equals("auto")) {
                body.put("tool_choice", "auto");
            } else if (type.equals("required") || type.equals("any")) {
                body.put("tool_choice", "required");
            } else if (type.equals("function")) {
                JSONObject fn = c.getJSONObject("function");
                if (fn != null && fn.getString("name") != null) {
                    body.put("tool_choice", "required");
                } else {
                    body.put("tool_choice", "auto");
                }
            }
        }
    }

    /** 上游不接受 effort "off"（adapter 的关闭思考拼写），从线上剥掉 */
    private static void dropUnsupportedEffort(JSONObject body) {
        if ("off".equals(body.getString("reasoning_effort"))) body.remove("reasoning_effort");
    }

    /* ==================== 错误分类 ==================== */

    /** 照 xdpool 3.5.8 classifyUpstreamError：402/积分码 -> hard_credit；400/403/2xx 风控码 -> account_blocked；401 -> session_dead */
    public static String classify(int status, String body) {
        String text = body == null ? "" : body;
        if (status == 402) return WbUpstreamException.KIND_HARD_CREDIT;
        if (status == 429) return WbUpstreamException.KIND_SOFT_RATE;
        // 11140/11141 在 HTTP 400 与 403 下都判为账号级风控（401 例外，仍按会话失效处理）
        if (status == 400 || status == 403 || (status >= 200 && status < 300)) {
            for (String code : RISK_BLOCK_CODES) {
                if (hasCode(text, code)) return WbUpstreamException.KIND_ACCOUNT_BLOCKED;
            }
        }
        if (status == 401) return WbUpstreamException.KIND_SESSION_DEAD;
        String lower = text.toLowerCase();
        // 业务码先于文案：14018/14003 是上游积分耗尽的稳定 code，文案改版不影响判定
        for (String code : HARD_CREDIT_CODES) {
            if (hasCode(text, code)) return WbUpstreamException.KIND_HARD_CREDIT;
        }
        for (String marker : HARD_CREDIT_MARKERS) {
            if (lower.contains(marker.toLowerCase()) || text.contains(marker)) return WbUpstreamException.KIND_HARD_CREDIT;
        }
        for (String marker : SESSION_DEAD_MARKERS) {
            if (text.contains(marker)) return WbUpstreamException.KIND_SESSION_DEAD;
        }
        if (status == 403 && (text.contains("异常行为")
                || lower.contains("restricted") || lower.contains("request illegal"))) {
            return WbUpstreamException.KIND_ACCOUNT_BLOCKED;
        }
        if (status == 404) return WbUpstreamException.KIND_NOT_FOUND;
        if (status >= 500) return WbUpstreamException.KIND_SERVER;
        return WbUpstreamException.KIND_CLIENT;
    }

    private static boolean hasCode(String text, String code) {
        return text.contains("\"code\":" + code) || text.contains("\"code\": " + code)
                || text.contains("\"code\":\"" + code + "\"");
    }

    /** 200 JSON 信封的业务码分类（xdpool classifyEnvelopeCode） */
    public static String classifyEnvelopeCode(int code) {
        String s = String.valueOf(code);
        for (String r : RISK_BLOCK_CODES) if (s.equals(r)) return WbUpstreamException.KIND_ACCOUNT_BLOCKED;
        for (String c : HARD_CREDIT_CODES) if (s.equals(c)) return WbUpstreamException.KIND_HARD_CREDIT;
        if (s.equals("12153")) return WbUpstreamException.KIND_SESSION_DEAD;
        return null;
    }

    /** 从上游失败详情里抽出可读信息（displayMsg.zh/en 优先），隐藏 token */
    public static String extractDisplayErrorMessage(String body) {
        String trimmed = body == null ? "" : body.trim();
        if (!trimmed.startsWith("{")) return null;
        try {
            JSONObject obj = JSON.parseObject(trimmed);
            if (obj == null) return null;
            JSONObject displayMsg = obj.getJSONObject("displayMsg");
            if (displayMsg != null) {
                String zh = displayMsg.getString("zh");
                if (zh != null && !zh.trim().isEmpty()) return zh.trim();
                String en = displayMsg.getString("en");
                if (en != null && !en.trim().isEmpty()) return en.trim();
            }
            String msg = obj.getString("msg");
            if (msg != null && !msg.trim().isEmpty()) return msg.trim();
        } catch (Exception ignore) {
            // 非 JSON 保持原样
        }
        return null;
    }

    /** 上游失败 -> 重试候选链上的下一个免费模型：积分不足/模型不可用/无权限类错误；WAF 拦截不算 */
    public static boolean isModelFallbackRetryable(WbUpstreamException e) {
        String detail = e.getMessage() == null ? "" : e.getMessage();
        if (WbUpstreamException.KIND_HARD_CREDIT.equals(e.getKind())
                || WbUpstreamException.KIND_NOT_FOUND.equals(e.getKind())) return true;
        if (WbUpstreamException.KIND_CLIENT.equals(e.getKind()) && !detail.contains("拦截")
                && detail.matches("(?i).*(积分|额度|credit|免费|权限|forbidden|not allowed|无权|模型不存在|invalid model|unknown model).*")) {
            return true;
        }
        return false;
    }

    /**
     * 上游 WAF 指纹拦截：code 11128「Illegal API invocation from an unapproved channel」/「请求被拦截，请重新发送」。
     * 换账号/换模型都没用（同一份 system 内容在任何账号上都会被拦），只能降指纹后重发。
     */
    public static boolean isWafBlocked(WbUpstreamException e) {
        if (!WbUpstreamException.KIND_CLIENT.equals(e.getKind())) return false;
        String detail = e.getMessage() == null ? "" : e.getMessage();
        String lower = detail.toLowerCase();
        return detail.contains("拦截") || lower.contains("unapproved channel") || detail.contains("11128");
    }

    /* ==================== 小工具 ==================== */

    private String chatBase(WbCredential cred) {
        return cred.isGlobal() ? "https://www.workbuddy.ai" : CN_CHAT_BASE;
    }

    private String billingBase(WbCredential cred) {
        return cred.isGlobal() ? "https://www.workbuddy.ai" : CN_BILLING_BASE;
    }

    private String originReferer(WbCredential cred) {
        return cred.isGlobal() ? "https://www.workbuddy.ai" : CN_BILLING_BASE;
    }

    /** chat UA：按区域对齐 opencode-workbuddy-auth@0.2.81（CN 5.13.2 / 国际 5.12.5） */
    private String chatUserAgent(WbCredential cred) {
        return cred.isGlobal() ? CLIENT_UA_GLOBAL : CLIENT_UA_CN;
    }

    private String ideVersion(WbCredential cred) {
        return cred.isGlobal() ? IDE_VERSION_GLOBAL : (clientVersion == null || clientVersion.isEmpty() ? IDE_VERSION_CN : clientVersion);
    }

    /* ---------------- 池记账委托（ChatService 调用） ---------------- */

    public void onSuccess(String accountId) { accountPool.onSuccess(accountId); }

    /** 主凭据被判死时轮换到同账号的备用凭据（有备用返回 true） */
    public boolean rotateCredential(String accountId) { return accountPool.rotateCredential(accountId); }

    public void onCredentialDead(String accountId, String reason) { accountPool.onCredentialDead(accountId, reason); }

    /** 账号被上游风控限制（403 异常行为）：重登无效，长冷却等申诉 */
    public void onAccountRestricted(String accountId, String reason) { accountPool.onAccountRestricted(accountId, reason); }

    public void onModelRateLimited(String accountId, String model) { accountPool.onModelRateLimited(accountId, model); }

    /** 按上游 reset/Retry-After 精确冷却 */
    public void onModelRateLimited(String accountId, String model, Long waitMs) {
        accountPool.onModelRateLimited(accountId, model, waitMs);
    }

    /** 同一模型最早的冷却恢复剩余时长（ms），供 429 文案给出等待时间 */
    public Long soonestRecoveryMs(String model) { return accountPool.soonestRecoveryMs(model); }

    public void onHardCredit(String accountId) { accountPool.onHardCredit(accountId); }

    private static String brief(String s) {
        if (s == null) return "";
        return s.length() > 160 ? s.substring(0, 160) : s;
    }

    private static String excerpt(String s) {
        if (s == null) return "";
        String display = extractDisplayErrorMessage(s);
        String text = display != null ? display : s;
        return text.length() > 400 ? text.substring(0, 400) : text;
    }

    /** 默认模型（wxyd.wbgateway.default-model，未知模型/未自选时兜底） */
    public String getDefaultModel() {
        return defaultModel;
    }

    public List<String> fallbackModelIds() {
        return Collections.unmodifiableList(java.util.Arrays.asList(FALLBACK_MODELS));
    }
}
