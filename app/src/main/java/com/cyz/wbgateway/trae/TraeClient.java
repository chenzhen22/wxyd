package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * TRAE（企业版）HTTP 客户端：凭据 Exchange/刷新（rotation merge）、用户信息、
 * 企业资源包余额、SOLO 鉴权头。协议照 xdpool vendor/channel-pack trae*.ts。
 * <p>
 * 凭据只有一份（手动粘贴 refresh_token），落盘 data/trae/credential.json。
 * 刷新必须 merge 回写：ExchangeToken 会轮换 refresh_token，丢新值 = 下次刷新死。
 * 日志绝不含 token 值。
 */
@Component
@Slf4j
public class TraeClient {

    public static final String AGENT_HOST = "https://trae-api-cn.mchost.guru";
    public static final String OAUTH_HOST = "https://api.trae.com.cn";
    public static final String UG_HOST = "https://api.trae.cn";
    public static final String CLIENT_ID = "en1oxy7wnw8j9n";
    public static final String APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8";
    public static final String IDE_VERSION = "0.1.52";
    public static final String IDE_VERSION_CODE = "20260811";
    public static final String DEVICE_BRAND = "Apple";
    public static final String OS_VERSION = "macOS 15.7.4";
    public static final String USER_AGENT = "Trae/0.1.52";

    private static final String EXCHANGE_PATH = "/cloudide/api/v3/trae/oauth/ExchangeToken";
    private static final String USER_INFO_PATH = "/cloudide/api/v3/trae/GetUserInfo";
    private static final String ENT_USAGE_PATH = "/trae/api/v2/pay/ide_user_ent_usage";

    @Value("${wxyd.trae.enabled:true}")
    private boolean enabled;

    public final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build();

    private volatile TraeCredentialStore.Credential cached;
    private volatile boolean refreshTokenDead;
    private volatile String lastRefreshError = "";

    private volatile long[] cachedUsage;
    private volatile long usageAt;

    /* ==================== 凭据 ==================== */

    public boolean isEnabled() {
        return enabled;
    }

    public synchronized boolean refreshTokenDead() {
        return refreshTokenDead;
    }

    public synchronized String lastRefreshError() {
        return lastRefreshError;
    }

    /** 当前凭据；access_token 临期（<60s）先静默刷新（rotation merge）。无凭据返回 null */
    public synchronized TraeCredentialStore.Credential credential() {
        TraeCredentialStore.Credential c = cached;
        if (c != null && c.expiresAtMs > 0
                && c.expiresAtMs - System.currentTimeMillis() > 60_000L) return c;
        JSONObject payload = TraeCredentialStore.load();
        if (payload == null) {
            cached = null;
            return null;
        }
        TraeCredentialStore.Credential fresh = TraeCredentialStore.fromPayload(payload);
        if (fresh == null || fresh.accessToken.isEmpty()) {
            cached = null;
            return null;
        }
        // 临期且有 refresh_token：先刷新（失败保留旧 token，可能还活着，由上游判死兜底）
        if (fresh.expiresAtMs > 0 && fresh.expiresAtMs - System.currentTimeMillis() <= 60_000L
                && fresh.refreshable()) {
            try {
                refresh(fresh);
                fresh = TraeCredentialStore.fromPayload(TraeCredentialStore.load());
            } catch (IllegalStateException e) {
                // refresh_token 判死：保留旧凭据，死标志置位（status 展示、open() 拦截）
                refreshTokenDead = true;
                lastRefreshError = e.getMessage();
                log.warn("[TRAE] 刷新失败（refresh_token 可能已失效）：{}", e.getMessage());
            } catch (Exception e) {
                lastRefreshError = TraeCredentialStore.brief(e.getMessage());
                log.warn("[TRAE] 刷新网络异常（保留旧凭据重试）：{}", lastRefreshError);
            }
        }
        if (fresh == null || fresh.accessToken.isEmpty()) {
            cached = null;
            return null;
        }
        cached = fresh;
        return fresh;
    }

    /** 粘贴 refresh_token 入口：Exchange → GetUserInfo → 落盘。成功后清死标志 */
    public synchronized TraeCredentialStore.Credential exchangeFromRefreshToken(String refreshToken) {
        if (refreshToken == null || refreshToken.trim().isEmpty()) {
            throw new IllegalStateException("refresh_token 不能为空");
        }
        refreshToken = refreshToken.trim();
        JSONObject exchangeBody = new JSONObject();
        exchangeBody.put("ClientID", CLIENT_ID);
        exchangeBody.put("RefreshToken", refreshToken);
        exchangeBody.put("ClientSecret", "-");
        exchangeBody.put("UserID", "");
        JSONObject exchange = postJson(OAUTH_HOST + EXCHANGE_PATH, exchangeBody, null);
        JSONObject result = resultOf(exchange);
        String accessToken = str(result, "Token", "token", "accessToken");
        String newRefresh = str(result, "RefreshToken", "refreshToken");
        if (accessToken.isEmpty()) {
            // 200 但无 Token = refresh_token 已失效（xdpool 终态判定）
            throw new IllegalStateException("refresh_token 已失效，请重新获取");
        }
        long tokenExpireAt = firstLong(result, "TokenExpireAt", "tokenExpireAt");
        long tokenExpireDuration = firstLong(result, "TokenExpireDuration", "tokenExpireDuration");
        long expiresAtMs = resolveExpiry(tokenExpireAt, tokenExpireDuration);

        TraeCredentialStore.Credential c = new TraeCredentialStore.Credential();
        c.accessToken = accessToken;
        c.refreshToken = !newRefresh.isEmpty() ? newRefresh : refreshToken;
        c.expiresAtMs = expiresAtMs;
        fetchUserInfo(c);
        if (c.uid.isEmpty()) {
            throw new IllegalStateException("未能确定 uid（GetUserInfo 无 UserID）");
        }
        // 保留旧 machineId/deviceId（若曾粘贴过），否则 save() 首次生成
        JSONObject old = TraeCredentialStore.load();
        if (old != null) {
            c.machineId = TraeCredentialStore.text(old, "machineId");
            c.deviceId = TraeCredentialStore.text(old, "deviceId");
        }
        TraeCredentialStore.save(TraeCredentialStore.toPayload(c));
        refreshTokenDead = false;
        lastRefreshError = "";
        cached = c;
        cachedUsage = null;
        log.info("[TRAE] 凭据已更新：uid={} enterprise={} expires={}", c.uid, c.enterpriseId,
                c.expiresAtMs > 0 ? new java.util.Date(c.expiresAtMs) : "未知");
        return c;
    }

    /** 401/403 后强制刷新一次（provider 重试用）；refresh_token 失效抛 IllegalStateException */
    public synchronized void forceRefresh() {
        TraeCredentialStore.Credential c = cached != null ? cached
                : TraeCredentialStore.fromPayload(TraeCredentialStore.load());
        if (c == null || !c.refreshable()) {
            throw new IllegalStateException("无 refresh_token，请在管理页重新粘贴凭据");
        }
        refresh(c);
        cached = c;
    }

    /** 静默刷新（rotation merge）：新 access/refresh/expires 覆盖，身份与设备字段保留 */
    private synchronized void refresh(TraeCredentialStore.Credential current) {
        JSONObject body = new JSONObject();
        body.put("ClientID", CLIENT_ID);
        body.put("RefreshToken", current.refreshToken);
        body.put("ClientSecret", "-");
        body.put("UserID", current.uid);
        JSONObject exchange = postJson(OAUTH_HOST + EXCHANGE_PATH, body, null);
        JSONObject result = resultOf(exchange);
        String accessToken = str(result, "Token", "token", "accessToken");
        if (accessToken.isEmpty()) {
            throw new IllegalStateException("refresh_token 已失效，请重新粘贴凭据");
        }
        String newRefresh = str(result, "RefreshToken", "refreshToken");
        current.accessToken = accessToken;
        // 轮换 merge：响应带新 refresh_token 才覆盖（否则保留旧的）
        if (!newRefresh.isEmpty()) current.refreshToken = newRefresh;
        current.expiresAtMs = resolveExpiry(firstLong(result, "TokenExpireAt", "tokenExpireAt"),
                firstLong(result, "TokenExpireDuration", "tokenExpireDuration"));
        TraeCredentialStore.save(TraeCredentialStore.toPayload(current));
        refreshTokenDead = false;
        lastRefreshError = "";
    }

    /** GetUserInfo：补 uid/昵称/企业ID/脱敏手机邮箱（失败不阻断，uid 由调用方校验） */
    private void fetchUserInfo(TraeCredentialStore.Credential c) {
        try {
            JSONObject body = new JSONObject();
            body.put("ReqSource", "IDE");
            body.put("IDEVersion", IDE_VERSION);
            Map<String, String> extra = new LinkedHashMap<>();
            extra.put("X-Cloudide-Token", c.accessToken);
            JSONObject resp = postJson(OAUTH_HOST + USER_INFO_PATH, body, extra);
            JSONObject result = resultOf(resp);
            c.uid = str(result, "UserID", "userId", "uid");
            c.nickname = str(result, "ScreenName", "screenName");
            c.enterpriseId = str(result, "EnterpriseID", "enterpriseId");
            c.phone = str(result, "NonPlainTextMobile", "nonPlainTextMobile");
            c.email = str(result, "NonPlainTextEmail", "nonPlainTextEmail");
        } catch (Exception e) {
            log.warn("[TRAE] GetUserInfo 失败（不影响凭据保存）：{}", TraeCredentialStore.brief(e.getMessage()));
        }
    }

    /* ==================== 企业资源包余额 ==================== */

    /** [remaining, -1]；失败 [-1,-1]。缓存 10 分钟 */
    public long[] usage() {
        long[] u = cachedUsage;
        if (u != null && System.currentTimeMillis() - usageAt < 10 * 60_000L) return u;
        try {
            TraeCredentialStore.Credential c = credential();
            if (c == null) return new long[]{-1, -1};
            JSONObject body = new JSONObject();
            body.put("require_usage", true);
            body.put("req_source", 2);
            JSONObject resp = postJson(UG_HOST + ENT_USAGE_PATH, body, null);
            JSONArray packs = resp == null ? null
                    : resp.getJSONArray("user_entitlement_pack_list") != null
                    ? resp.getJSONArray("user_entitlement_pack_list")
                    : resp.getJSONArray("UserEntitlementPackList");
            long remaining = -1;
            if (packs != null) {
                remaining = 0;
                for (int i = 0; i < packs.size(); i++) {
                    JSONObject pack = packs.getJSONObject(i);
                    if (pack == null) continue;
                    JSONObject base = pack.getJSONObject("entitlement_base_info");
                    if (base == null) base = pack.getJSONObject("EntitlementBaseInfo");
                    JSONObject quota = base == null ? null
                            : base.getJSONObject("quota") != null ? base.getJSONObject("quota")
                            : base.getJSONObject("Quota");
                    if (quota == null) continue;
                    long limit = quota.getLongValue("credits_limit");
                    if (limit <= 0) limit = quota.getLongValue("CreditsLimit");
                    if (limit <= 0) continue;
                    JSONObject usageObj = pack.getJSONObject("usage");
                    if (usageObj == null) usageObj = pack.getJSONObject("Usage");
                    long used = usageObj == null ? 0 : usageObj.getLongValue("credits_amount");
                    if (used <= 0 && usageObj != null) used = usageObj.getLongValue("CreditsAmount");
                    remaining += limit - used;
                }
            }
            u = new long[]{remaining, -1};
        } catch (Exception e) {
            log.warn("[TRAE] 余额查询失败：{}", TraeCredentialStore.brief(e.getMessage()));
            u = new long[]{-1, -1};
        }
        cachedUsage = u;
        usageAt = System.currentTimeMillis();
        return u;
    }

    /* ==================== SOLO 鉴权头（xdpool traeSOLOHeaders 整表） ==================== */

    public static Map<String, String> soloHeaders(TraeCredentialStore.Credential c, boolean stream) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/json");
        h.put("Accept", stream ? "text/event-stream" : "application/json");
        h.put("User-Agent", USER_AGENT);
        h.put("Authorization", "Cloud-IDE-JWT " + c.accessToken);
        h.put("X-Cloudide-Token", c.accessToken);
        h.put("X-Ide-Token", c.accessToken);
        h.put("X-Uid", c.uid);
        h.put("X-App-Id", APP_ID);
        h.put("X-App-Version", "default");
        h.put("X-Ide-Version", IDE_VERSION);
        h.put("X-Ide-Version-Code", IDE_VERSION_CODE);
        h.put("X-App-Version-Code", IDE_VERSION_CODE);
        h.put("X-Ide-Version-Type", "stable");
        h.put("X-Device-Type", "macos");
        h.put("X-OS-Version", OS_VERSION);
        h.put("X-Device-Brand", DEVICE_BRAND);
        h.put("Request-Traffic-Type", "prod");
        if (!isBlank(c.machineId)) h.put("X-Machine-Id", c.machineId);
        if (!isBlank(c.deviceId)) h.put("X-Device-Id", c.deviceId);
        return h;
    }

    /* ==================== 管理端点用的状态 ==================== */

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        TraeCredentialStore.Credential c = null;
        try {
            c = credential();
        } catch (Exception ignore) {
        }
        out.put("signedIn", c != null);
        if (c != null) {
            out.put("user", c.nickname.isEmpty() ? c.uid : c.nickname);
            out.put("uid", c.uid);
            out.put("enterpriseId", c.enterpriseId);
            out.put("phone", c.phone);
            out.put("email", c.email);
            out.put("expiresAtMs", c.expiresAtMs);
            out.put("usable", c.expiresAtMs <= 0 || c.expiresAtMs > System.currentTimeMillis());
        }
        out.put("refreshTokenDead", refreshTokenDead);
        if (!lastRefreshError.isEmpty()) out.put("refreshError", lastRefreshError);
        long[] u = usage();
        out.put("credits", u[0]);
        return out;
    }

    /* ==================== HTTP helpers ==================== */

    private JSONObject postJson(String url, JSONObject body, Map<String, String> extraHeaders) {
        Request.Builder rb = new Request.Builder().url(url)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), body.toJSONString()));
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) rb.header(e.getKey(), e.getValue());
        }
        try (Response resp = http.newCall(rb.build()).execute()) {
            String text = resp.body() == null ? "" : resp.body().string();
            if (resp.code() == 401 || resp.code() == 403) {
                throw new IllegalStateException("refresh_token 已失效，请重新粘贴凭据（HTTP " + resp.code() + "）");
            }
            if (resp.code() < 200 || resp.code() >= 300) {
                throw new java.io.IOException("HTTP " + resp.code() + "：" + TraeCredentialStore.brief(text));
            }
            JSONObject parsed = JSON.parseObject(text);
            if (parsed == null) throw new java.io.IOException("响应不是 JSON 对象");
            return parsed;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(TraeCredentialStore.brief(e.getMessage()), e);
        }
    }

    /** 兼容 Result/result 两种信封 */
    static JSONObject resultOf(JSONObject resp) {
        if (resp == null) return new JSONObject();
        JSONObject r = resp.getJSONObject("Result");
        if (r == null) r = resp.getJSONObject("result");
        return r == null ? new JSONObject() : r;
    }

    static String str(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.getString(k);
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    static long firstLong(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.get(k);
            if (v instanceof Number) return ((Number) v).longValue();
            if (v instanceof String && ((String) v).matches("-?\\d+")) return Long.parseLong((String) v);
        }
        return 0;
    }

    /** 过期时间解析：绝对值(ms/s) → duration 秒 → 0 未知 */
    static long resolveExpiry(long expireAt, long durationSec) {
        if (expireAt > 1_000_000_000_000L) return expireAt;
        if (expireAt > 0) return expireAt * 1000L;
        if (durationSec > 0) return System.currentTimeMillis() + durationSec * 1000L;
        return 0;
    }

    static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
