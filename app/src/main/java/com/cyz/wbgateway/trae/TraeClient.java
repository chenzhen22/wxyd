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
 * TRAE（企业版）HTTP 客户端：凭据换取/刷新（rotation merge）、企业资源包余额、
 * SOLO 鉴权头。协议照 xdpool vendor/channel-pack trae*.ts + 企业版实测（2026-12-03）。
 * <p>
 * <b>企业版与个人版是两套凭据体系</b>（实测结论）：
 * <ul>
 *   <li>个人版：api.trae.com.cn ExchangeToken（带 ClientID）；企业版：
 *       <b>console.enterprise.trae.cn/cloudide/api/v3/trae/oauth/ExchangeToken，
 *       body 只有 {RefreshToken}，不带 ClientID</b>；</li>
 *   <li>企业控制台「个人令牌」页签发的 API token 不能当 IDE 凭据（实测 401）；</li>
 *   <li>企业租户 IDE 模型目录（batch_get_detail_param）返回空——模型名直传
 *       （glm-5.3 等），目录走内置表（见 {@link TraeCatalog}）；</li>
 *   <li>对话可用的凭据形态：Exchange 出的 Cloud-IDE-JWT（企业版同形态）。</li>
 * </ul>
 * 粘贴模式支持两种输入：IDE 回调的 userJwt.Token（JWT 直用，14 天）或 refresh_token
 * （走企业版 Exchange 轮换续期）。refresh_token 属于秘密，日志绝不落值。
 */
@Component
@Slf4j
public class TraeClient {

    public static final String AGENT_HOST = "https://trae-api-cn.mchost.guru";
    public static final String OAUTH_HOST = "https://api.trae.com.cn";
    public static final String UG_HOST = "https://api.trae.cn";
    /** 企业版 Exchange/用户信息（个人版走 OAUTH_HOST，两者 body 形态不同） */
    public static final String ENT_HOST = "https://console.enterprise.trae.cn";
    public static final String CLIENT_ID = "en1oxy7wnw8j9n";
    /** 新版真 IDE（3.4.x，PKCE 流）的 client_id——storage.json 提取的 RT 绑定此 client（2026-12-25 实测） */
    public static final String CLIENT_ID_IDE34 = "ono9krqynydwx5";
    public static final String APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8";
    public static final String IDE_VERSION = "0.1.52";
    public static final String IDE_VERSION_CODE = "20260811";
    public static final String DEVICE_BRAND = "Apple";
    public static final String OS_VERSION = "macOS 15.7.4";
    public static final String USER_AGENT = "Trae/0.1.52";

    private static final String EXCHANGE_PATH = "/cloudide/api/v3/trae/oauth/ExchangeToken";
    private static final String USER_INFO_PATH = "/cloudide/api/v3/trae/GetUserInfo";
    private static final String ENT_USAGE_PATH = "/trae/api/v2/pay/ide_user_ent_usage";
    private static final String CHECKIN_STATUS_PATH = "/trae/api/v2/ug/checkin_credits/status";
    private static final String CHECKIN_CLAIM_PATH = "/trae/api/v2/ug/checkin_credits/claim";

    /** 凭据槽位：企业版（credential.json）/ 个人版（credential-personal.json） */
    public enum Slot {
        ENTERPRISE, PERSONAL
    }

    /** 单槽位运行态（缓存/死标志/最近刷新错误）；企业资源包余额缓存类级仅企业槽（个人版无 ide_user_ent_usage） */
    private static class SlotState {
        TraeCredentialStore.Credential cached;
        boolean rtDead;
        String lastError = "";
    }

    private final Map<Slot, SlotState> states = new LinkedHashMap<>();
    {
        states.put(Slot.ENTERPRISE, new SlotState());
        states.put(Slot.PERSONAL, new SlotState());
    }

    private static String fileName(Slot slot) {
        return slot == Slot.PERSONAL ? TraeCredentialStore.PERSONAL_FILE : TraeCredentialStore.DEFAULT_FILE;
    }

    /** 企业资源包余额缓存（仅企业槽使用，个人版不走 ide_user_ent_usage） */
    private volatile long[] cachedUsage;
    private volatile long usageAt;

    @Value("${wxyd.trae.enabled:true}")
    private boolean enabled;

    /** 个人版槽位开关（默认开启；无个人凭据时各处自动跳过） */
    @Value("${wxyd.trae.personal.enabled:true}")
    private boolean personalEnabled;

    public final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build();

    /* ==================== 凭据 ==================== */

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isPersonalEnabled() {
        return personalEnabled;
    }

    /** personalEnabled 别名（Provider 池可见性用，语义同 isPersonalEnabled） */
    public boolean personalEnabledFlag() {
        return personalEnabled;
    }

    /** 个人版资源包余额（实时查，不缓存；失败 -1）——Provider 账号池行展示用 */
    public long personalCredits() {
        return personalUsage();
    }

    public synchronized boolean refreshTokenDead() {
        return refreshTokenDead(Slot.ENTERPRISE);
    }

    public synchronized boolean refreshTokenDead(Slot slot) {
        return state(slot).rtDead;
    }

    public synchronized String lastRefreshError() {
        return lastRefreshError(Slot.ENTERPRISE);
    }

    public synchronized String lastRefreshError(Slot slot) {
        return state(slot).lastError;
    }

    private SlotState state(Slot slot) {
        SlotState s = states.get(slot);
        if (s == null) {
            s = new SlotState();
            states.put(slot, s);
        }
        return s;
    }

    /** 当前凭据（企业槽）；access_token 临期（<60s）先静默刷新（rotation merge）。无凭据返回 null */
    public synchronized TraeCredentialStore.Credential credential() {
        return credential(Slot.ENTERPRISE);
    }

    /** 指定槽位当前凭据；access_token 临期（<60s）先静默刷新（rotation merge）。无凭据返回 null */
    public synchronized TraeCredentialStore.Credential credential(Slot slot) {
        SlotState st = state(slot);
        TraeCredentialStore.Credential c = st.cached;
        if (c != null && c.expiresAtMs > 0
                && c.expiresAtMs - System.currentTimeMillis() > 60_000L) return c;
        JSONObject payload = TraeCredentialStore.load(fileName(slot));
        if (payload == null) {
            st.cached = null;
            return null;
        }
        TraeCredentialStore.Credential fresh = TraeCredentialStore.fromPayload(payload);
        if (fresh == null || fresh.accessToken.isEmpty()) {
            st.cached = null;
            return null;
        }
        // 临期且有 refresh_token：先刷新（失败保留旧 token，可能还活着，由上游判死兜底）
        if (fresh.expiresAtMs > 0 && fresh.expiresAtMs - System.currentTimeMillis() <= 60_000L
                && fresh.refreshable()) {
            try {
                refresh(slot, fresh);
                fresh = TraeCredentialStore.fromPayload(TraeCredentialStore.load(fileName(slot)));
            } catch (IllegalStateException e) {
                // refresh_token 判死：保留旧凭据，死标志置位（status 展示、open() 拦截）
                st.rtDead = true;
                st.lastError = e.getMessage();
                log.warn("[TRAE] 刷新失败（refresh_token 可能已失效，槽位={}）：{}", slot, e.getMessage());
            } catch (Exception e) {
                st.lastError = TraeCredentialStore.brief(e.getMessage());
                log.warn("[TRAE] 刷新网络异常（保留旧凭据重试，槽位={}）：{}", slot, st.lastError);
            }
        }
        if (fresh == null || fresh.accessToken.isEmpty()) {
            st.cached = null;
            return null;
        }
        st.cached = fresh;
        return fresh;
    }

    /**
     * 粘贴入口（自动识别凭据形态）：
     * <ul>
     *   <li>JWT（eyJ 开头 / IDE 回调 userJwt.Token）→ 直用，expires 从 JWT exp 解析；</li>
     *   <li>refresh_token → 企业版 Exchange（{RefreshToken}，无 ClientID）轮换换取；</li>
     *   <li>IDE 回调整段 URL → 解析出 userJwt.Token / refreshToken 再走上面两条。</li>
     * </ul>
     * uid/昵称/租户：优先取粘贴内容里携带的 userInfo（企业回调自带 UserID/TenantID），
     * 没有就从 JWT payload 的 data.user_id / data.tob_tenant_id 解析。
     */
    public synchronized TraeCredentialStore.Credential exchangeFromInput(String input) {
        if (input == null || input.trim().isEmpty()) {
            throw new IllegalStateException("凭据不能为空");
        }
        input = input.trim();

        // 形态 1：IDE 回调整段 URL（含 userJwt= / refreshToken= 参数）
        if (input.startsWith("http")) {
            return ingestCallbackUrl(input);
        }

        // 形态 2：裸 JWT（eyJ 开头）——直用，exp 从 payload 解析
        if (input.startsWith("eyJ")) {
            return ingestJwt(input, "");
        }

        // 形态 3：refresh_token → 企业版 Exchange
        return exchangeEnterprise(input, "", "", "");
    }

    /** IDE 回调 URL：解析 userJwt/refreshToken/userInfo 三段 */
    private TraeCredentialStore.Credential ingestCallbackUrl(String url) {
        java.net.URI uri;
        try {
            uri = java.net.URI.create(url);
        } catch (Exception e) {
            throw new IllegalStateException("回调 URL 无法解析");
        }
        String query = uri.getQuery() == null ? "" : uri.getQuery();
        String userJwtRaw = queryParam(query, "userJwt");
        String refreshParam = queryParam(query, "refreshToken");
        String userInfoRaw = queryParam(query, "userInfo");

        String uid = "", nickname = "", tenantId = "";
        JSONObject userInfo = jsonParam(userInfoRaw);
        if (userInfo != null) {
            // 回调的 userInfo 是 {UserInfo:{UserID,Name,TenantID,...}} 或直接的 {UserID,...}
            JSONObject u = userInfo.getJSONObject("UserInfo");
            if (u == null) u = userInfo.getJSONObject("userInfo");
            if (u == null) u = userInfo;
            uid = text(u, "UserID", "userId", "uid");
            nickname = text(u, "Name", "name", "ScreenName", "screenName");
            tenantId = text(u, "TenantID", "tenantId");
        }

        if (!userJwtRaw.isEmpty()) {
            JSONObject jwt = jsonParam(userJwtRaw);
            String token = jwt == null ? "" : text(jwt, "Token", "token");
            String rt = jwt == null ? "" : text(jwt, "RefreshToken", "refreshToken");
            if (!token.isEmpty()) return ingestJwt(token, uid, nickname, tenantId, rt);
            throw new IllegalStateException("回调 URL 的 userJwt 里没有 Token");
        }
        if (!refreshParam.isEmpty()) {
            return exchangeEnterprise(refreshParam, uid, nickname, tenantId);
        }
        throw new IllegalStateException("回调 URL 未携带 userJwt.Token 或 refreshToken");
    }

    /** JWT 直用：exp 从 payload.data.exp（企业版）或 exp（个人版）解析；落到指定槽位文件 */
    private TraeCredentialStore.Credential ingestJwt(String token, String uid, String nickname,
                                                     String tenantId, String refreshToken) {
        return ingestJwt(Slot.ENTERPRISE, token, uid, nickname, tenantId, refreshToken);
    }

    private TraeCredentialStore.Credential ingestJwt(Slot slot, String token, String uid, String nickname,
                                                     String tenantId, String refreshToken) {
        TraeCredentialStore.Credential c = buildJwtCredential(token, uid, nickname, tenantId, refreshToken);
        store(slot, c);
        log.info("[TRAE] 凭据已更新（JWT 直用，槽位={}）：uid={} tenant={} expires={}",
                slot, c.uid, c.enterpriseId, new java.util.Date(c.expiresAtMs));
        return c;
    }

    /** JWT → 凭据（不落盘）：uid/昵称/租户从 payload 兜底解析，exp 必须可解析 */
    private TraeCredentialStore.Credential buildJwtCredential(String token, String uid, String nickname,
                                                              String tenantId, String refreshToken) {
        String uid2 = uid, nickname2 = nickname, tenant2 = tenantId;
        try {
            String[] parts = token.split("\\.");
            if (parts.length >= 2) {
                JSONObject payload = JSON.parseObject(new String(
                        java.util.Base64.getUrlDecoder().decode(padBase64(parts[1])),
                        java.nio.charset.StandardCharsets.UTF_8));
                JSONObject data = payload.getJSONObject("data");
                if (data != null) {
                    if (uid2.isEmpty()) uid2 = text(data, "user_id", "id");
                    if (tenant2.isEmpty()) tenant2 = text(data, "tob_tenant_id", "tenant_id");
                    if (nickname2.isEmpty()) nickname2 = text(data, "email");
                } else {
                    if (uid2.isEmpty()) uid2 = text(payload, "sub");
                    if (nickname2.isEmpty()) nickname2 = text(payload, "preferred_username");
                }
            }
        } catch (Exception e) {
            log.warn("[TRAE] JWT payload 解析失败（不影响凭据保存）：{}", TraeCredentialStore.brief(e.getMessage()));
        }
        long expMs = jwtExpMs(token);
        if (expMs <= 0) {
            throw new IllegalStateException("JWT 无法解析过期时间（可能不是 IDE 令牌）");
        }
        return newCredential(token, refreshToken, expMs, uid2, nickname2, tenant2);
    }

    private TraeCredentialStore.Credential ingestJwt(String token, String uid) {
        return ingestJwt(token, uid, "", "", "");
    }

    /** 个人版 RT 判死错误（code 30021 / RT 失效类文案）——粘贴降级判定用，package-private 便于测试 */
    static boolean isPersonalDeadError(String msg, int code) {
        if (code == 30021) return true;
        if (msg == null) return false;
        return msg.contains("失效") || msg.contains("已失效");
    }

    /**
     * 个人版粘贴入口（自动识别凭据形态，最终只落个人槽或企业槽）：
     * <ul>
     *   <li>裸 refresh_token：先按企业版 Exchange 试——成功即企业凭据（企业槽不动，落盘企业文件）；
     *       若报 RT 失效类错误（30021/「已失效」），再按个人版 Exchange 试一次，成功记入个人版槽；</li>
     *   <li>裸 JWT（eyJ 开头）：个人版凭据直用，落个人版槽；</li>
     *   <li>IDE 回调整段 URL：解析后一律走个人版路径（Exchange/JWT）。</li>
     * </ul>
     * 个人版换取成功后统一调 GetUserInfo 补 uid/昵称/手机号/邮箱（与回调流一致）。
     */
    public synchronized TraeCredentialStore.Credential exchangePersonalInput(String input) {
        if (input == null || input.trim().isEmpty()) {
            throw new IllegalStateException("凭据不能为空");
        }
        input = input.trim();

        // 形态 1：IDE 回调整段 URL → 个人版路径（个人槽）
        if (input.startsWith("http")) {
            return ingestPersonalCallbackUrl(input);
        }

        // 形态 2：裸 JWT（eyJ 开头）→ 个人版直用（个人槽）
        if (input.startsWith("eyJ")) {
            return ingestJwtToSlot(input, Slot.PERSONAL);
        }

        // 形态 3：refresh_token → 先企业 Exchange，RT 失效类错误再个人 Exchange
        try {
            return exchangeEnterprise(input, "", "", "");
        } catch (Exception e) {
            int code = 0;
            String msg = e.getMessage() == null ? "" : e.getMessage();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("code=(-?\\d+)").matcher(msg);
            if (m.find()) {
                try {
                    code = Integer.parseInt(m.group(1));
                } catch (Exception ignore) {
                }
            }
            if (!isPersonalDeadError(msg, code)) {
                throw e;
            }
            log.info("[TRAE] 企业 Exchange 报 RT 失效类错误，按个人版凭据重试（粘贴降级）");
        }
        return exchangePersonal(input, "", "", "");
    }

    /** 个人版回调 URL：解析 userJwt/refreshToken 后一律走个人版路径（落个人槽） */
    private TraeCredentialStore.Credential ingestPersonalCallbackUrl(String url) {
        JSONObject parsed = TraePersonalLoginService.parseTraeCallback(url);
        return ingestPersonalParsed(parsed.getString("refreshToken"), parsed.getString("accessToken"),
                parsed.getString("uid"), parsed.getString("nickname"));
    }

    /**
     * 个人版凭据落槽（已解析形态，回调用——解析只在 {@link TraePersonalLoginService#parseTraeCallback}
     * 做一次）：refreshToken 非空走个人版 Exchange；否则 accessToken（userJwt.Token）个人槽 JWT 直用。
     * 调用方保证两者至少一个非空（parseTraeCallback 已校验）。
     *
     * @param clientId RT 绑定的 client_id（null/空 = 旧伪造 IDE client）；storage.json 提取传 IDE34 client
     */
    synchronized TraeCredentialStore.Credential ingestPersonalParsed(String refreshToken, String accessToken,
                                                                     String uid, String nickname) {
        return ingestPersonalParsed(refreshToken, accessToken, uid, nickname, "");
    }

    /** 带 clientId 的落槽重载（storage.json 提取通道用——RT 绑定新 IDE 的 client） */
    synchronized TraeCredentialStore.Credential ingestPersonalParsed(String refreshToken, String accessToken,
                                                                     String uid, String nickname, String clientId) {
        if (!isBlank(refreshToken)) {
            return exchangePersonal(refreshToken, uid == null ? "" : uid, nickname == null ? "" : nickname, clientId);
        }
        TraeCredentialStore.Credential c = ingestJwtToSlot(accessToken, Slot.PERSONAL, uid == null ? "" : uid,
                nickname == null ? "" : nickname, "");
        if (!isBlank(clientId)) c.clientId = clientId;
        return c;
    }

    /** JWT 直用并落到指定槽位（个人版粘贴/回调用；企业槽入口走 ingestJwt） */
    private TraeCredentialStore.Credential ingestJwtToSlot(String token, Slot slot) {
        return ingestJwtToSlot(token, slot, "", "", "");
    }

    /** JWT 直用落个人槽（回调已解析形态：uid/昵称从回调 userInfo 带入） */
    private TraeCredentialStore.Credential ingestJwtToSlot(String token, Slot slot,
                                                           String uid, String nickname, String refreshToken) {
        TraeCredentialStore.Credential c = buildJwtCredential(token, uid, nickname, "", refreshToken);
        if (slot == Slot.PERSONAL) {
            c = getUserInfo(c);
        }
        store(slot, c);
        log.info("[TRAE] 个人版凭据已更新（JWT 直用）：uid={} expires={}",
                c.uid, c.expiresAtMs > 0 ? new java.util.Date(c.expiresAtMs) : "未知");
        return c;
    }

    /**
     * 个人版 Exchange：POST {OAUTH_HOST}/cloudide/api/v3/trae/oauth/ExchangeToken，
     * body {ClientID, ClientSecret:"-", RefreshToken, UserID}；信封 {code:0, Result|Data:{...}}。
     * 成功后 GetUserInfo 补 uid/昵称/手机号/邮箱，落个人槽。
     *
     * @param clientId RT 绑定的 client_id（null/空 = 旧伪造 IDE client）。RT 必须用签发它的
     *                 同一 client 换取，否则报 refresh token is not matched to the client。
     */
    private TraeCredentialStore.Credential exchangePersonal(String rt, String uid, String nickname, String clientId) {
        JSONObject body = new JSONObject();
        body.put("ClientID", isBlank(clientId) ? CLIENT_ID : clientId);
        body.put("ClientSecret", "-");
        body.put("RefreshToken", rt);
        body.put("UserID", uid);
        JSONObject resp = postJson(OAUTH_HOST + EXCHANGE_PATH, body, null);
        JSONObject data = resp.getJSONObject("Data");
        if (data == null) data = resultOf(resp);
        String token = text(data, "Token", "token", "accessToken");
        if (token.isEmpty()) {
            int code = resp.getIntValue("code");
            throw new IllegalStateException(isPersonalDeadError(resp.getString("message"), code)
                    ? "refresh_token 已失效，请重新获取个人版凭据"
                    : "refresh_token 换取失败（code=" + code + "）");
        }
        String newRt = text(data, "RefreshToken", "refreshToken");
        long expMs = resolveExpiry(firstLong(data, "TokenExpireAt", "tokenExpireAt"),
                firstLong(data, "TokenExpireDuration", "tokenExpireDuration"));
        if (expMs <= 0) expMs = jwtExpMs(token);
        TraeCredentialStore.Credential c = newCredential(token,
                newRt.isEmpty() ? rt : newRt, expMs, uid, nickname, "");
        c.clientId = isBlank(clientId) ? CLIENT_ID : clientId;
        c = getUserInfo(c);
        if (c.uid.isEmpty() && !uid.isEmpty()) c.uid = uid;
        if (c.nickname.isEmpty() && !nickname.isEmpty()) c.nickname = nickname;
        store(Slot.PERSONAL, c);
        log.info("[TRAE] 个人版凭据已更新（Exchange）：uid={} expires={}",
                c.uid, c.expiresAtMs > 0 ? new java.util.Date(c.expiresAtMs) : "未知");
        return c;
    }

    /**
     * GetUserInfo：POST {OAUTH_HOST}/cloudide/api/v3/trae/GetUserInfo，
     * body {ReqSource:"IDE", IDEVersion}，头 X-Cloudide-Token + 基本头。
     * 补 phone/email/nickname/uid/enterpriseId（驼峰与下划线两套 key 都试）；失败仅 warn 不阻断。
     */
    private TraeCredentialStore.Credential getUserInfo(TraeCredentialStore.Credential c) {
        try {
            JSONObject body = new JSONObject();
            body.put("ReqSource", "IDE");
            body.put("IDEVersion", IDE_VERSION);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("X-Cloudide-Token", c.accessToken);
            JSONObject resp = postJson(OAUTH_HOST + USER_INFO_PATH, body, headers);
            JSONObject u = resp.getJSONObject("Data");
            if (u == null) u = resultOf(resp);
            if (u == null || u.isEmpty()) return c;
            String uid = text(u, "uid", "user_id", "UserId", "UserID");
            String nickname = text(u, "screen_name", "screenName", "nickname", "Nickname", "name", "Name");
            String entId = text(u, "enterprise_id", "enterpriseId", "EnterpriseID");
            String phone = text(u, "phone", "Phone", "mobile");
            String email = text(u, "email", "Email");
            if (!uid.isEmpty()) c.uid = uid;
            if (!nickname.isEmpty()) c.nickname = nickname;
            if (!entId.isEmpty()) c.enterpriseId = entId;
            if (!phone.isEmpty()) c.phone = phone;
            if (!email.isEmpty()) c.email = email;
        } catch (Exception e) {
            log.warn("[TRAE] GetUserInfo 失败（不影响凭据保存）：{}", TraeCredentialStore.brief(e.getMessage()));
        }
        return c;
    }

    /** 企业版 Exchange：POST {ENT_HOST}/cloudide/api/v3/trae/oauth/ExchangeToken，body {RefreshToken}（无 ClientID） */
    private TraeCredentialStore.Credential exchangeEnterprise(String refreshToken,
                                                              String uid, String nickname, String tenantId) {
        JSONObject body = new JSONObject();
        body.put("RefreshToken", refreshToken);
        JSONObject resp = postJson(ENT_HOST + EXCHANGE_PATH, body, null);
        // 企业版信封：{code:0, Data:{Token, RefreshToken, TokenExpireAt, ...}}；个人版 Result 兼容
        JSONObject data = resp.getJSONObject("Data");
        if (data == null) data = resultOf(resp);
        String token = text(data, "Token", "token", "accessToken");
        if (token.isEmpty()) {
            int code = resp.getIntValue("code");
            throw new IllegalStateException(code == 30021
                    ? "refresh_token 已失效，请重新获取（企业版回调整段 URL 最稳）"
                    : "refresh_token 换取失败（code=" + code + "）");
        }
        String newRt = text(data, "RefreshToken", "refreshToken");
        long expMs = resolveExpiry(firstLong(data, "TokenExpireAt", "tokenExpireAt"),
                firstLong(data, "TokenExpireDuration", "tokenExpireDuration"));
        if (expMs <= 0) expMs = jwtExpMs(token);
        TraeCredentialStore.Credential c = newCredential(token, !newRt.isEmpty() ? newRt : refreshToken,
                expMs, uid, nickname, tenantId);
        store(c);
        log.info("[TRAE] 凭据已更新（Exchange）：uid={} tenant={} expires={}", c.uid, c.enterpriseId,
                c.expiresAtMs > 0 ? new java.util.Date(c.expiresAtMs) : "未知");
        return c;
    }

    private TraeCredentialStore.Credential newCredential(String token, String refreshToken, long expMs,
                                                         String uid, String nickname, String tenantId) {
        TraeCredentialStore.Credential c = new TraeCredentialStore.Credential();
        c.accessToken = token;
        c.refreshToken = refreshToken == null ? "" : refreshToken;
        c.expiresAtMs = expMs;
        c.uid = uid == null ? "" : uid;
        c.nickname = nickname == null ? "" : nickname;
        c.enterpriseId = tenantId == null ? "" : tenantId;
        return c;
    }

    /** 落盘企业槽 + 清死标志 + 保留/首次生成 machineId/deviceId + 清缓存（企业入口零改动） */
    private void store(TraeCredentialStore.Credential c) {
        store(Slot.ENTERPRISE, c);
        cachedUsage = null;
    }

    /** 落盘指定槽位文件：指纹 merge（已存的 machineId/deviceId 永不复用生成）、清死标志、清该槽缓存 */
    private void store(Slot slot, TraeCredentialStore.Credential c) {
        JSONObject old = TraeCredentialStore.load(fileName(slot));
        if (old != null) {
            c.machineId = TraeCredentialStore.text(old, "machineId");
            c.deviceId = TraeCredentialStore.text(old, "deviceId");
        }
        TraeCredentialStore.save(fileName(slot), TraeCredentialStore.toPayload(c));
        SlotState st = state(slot);
        st.rtDead = false;
        st.lastError = "";
        st.cached = c;
        if (slot == Slot.ENTERPRISE) cachedUsage = null;
    }

    /** 401/403 后强制刷新一次（provider 重试用）；refresh_token 失效抛 IllegalStateException */
    public synchronized void forceRefresh() {
        forceRefresh(Slot.ENTERPRISE);
    }

    /** 指定槽位 401/403 后强制刷新一次；refresh_token 失效抛 IllegalStateException */
    public synchronized void forceRefresh(Slot slot) {
        SlotState st = state(slot);
        TraeCredentialStore.Credential c = st.cached != null ? st.cached
                : TraeCredentialStore.fromPayload(TraeCredentialStore.load(fileName(slot)));
        if (c == null || !c.refreshable()) {
            throw new IllegalStateException("无 refresh_token，请在管理页重新粘贴凭据");
        }
        refresh(slot, c);
        st.cached = c;
    }

    /** 静默刷新（企业槽）：RT 按槽位固定走对应 Exchange */
    private synchronized void refresh(TraeCredentialStore.Credential current) {
        refresh(Slot.ENTERPRISE, current);
    }

    /**
     * 静默刷新：按槽位固定走对应 Exchange（不再按 RT 形态猜测）——
     * ENTERPRISE → {ENT_HOST} body {RefreshToken}；PERSONAL → {OAUTH_HOST} body 带 ClientID。
     */
    private synchronized void refresh(Slot slot, TraeCredentialStore.Credential current) {
        if (current.refreshToken.startsWith("eyJ")) {
            // RT 本身是 JWT（粘贴模式 JWT 直用无 RT）——刷新即重新校验 exp，直接成功返回
            return;
        }
        JSONObject body = new JSONObject();
        JSONObject exchange;
        if (slot == Slot.PERSONAL) {
            // RT 绑定签发时的 client——必须用同一 client 续期（credential 里存了提取来源的 client）
            body.put("ClientID", isBlank(current.clientId) ? CLIENT_ID : current.clientId);
            body.put("ClientSecret", "-");
            body.put("RefreshToken", current.refreshToken);
            body.put("UserID", current.uid);
            exchange = postJson(OAUTH_HOST + EXCHANGE_PATH, body, null);
        } else {
            body.put("RefreshToken", current.refreshToken);
            exchange = postJson(ENT_HOST + EXCHANGE_PATH, body, null);
        }
        JSONObject data = exchange.getJSONObject("Data");
        if (data == null) data = resultOf(exchange);
        String token = text(data, "Token", "token", "accessToken");
        if (token.isEmpty()) {
            int code = exchange.getIntValue("code");
            throw new IllegalStateException(code == 30021
                    ? "refresh_token 已失效，请重新粘贴凭据"
                    : "刷新失败（code=" + code + "）");
        }
        String newRt = text(data, "RefreshToken", "refreshToken");
        current.accessToken = token;
        // 轮换 merge：响应带新 refresh_token 才覆盖（否则保留旧的）
        if (!newRt.isEmpty()) current.refreshToken = newRt;
        long expMs = resolveExpiry(firstLong(data, "TokenExpireAt", "tokenExpireAt"),
                firstLong(data, "TokenExpireDuration", "tokenExpireDuration"));
        if (expMs > 0) current.expiresAtMs = expMs;
        TraeCredentialStore.save(fileName(slot), TraeCredentialStore.toPayload(current));
        SlotState st = state(slot);
        st.rtDead = false;
        st.lastError = "";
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
            JSONObject resp = postJson(UG_HOST + ENT_USAGE_PATH, body, soloHeaders(c, false));
            JSONArray packs = resp == null ? null
                    : resp.getJSONArray("user_entitlement_pack_list") != null
                    ? resp.getJSONArray("user_entitlement_pack_list")
                    : resp.getJSONArray("UserEntitlementPackList");
            // 空/无 quota 的资源包列表 = 不限量套餐（企业版常见），不能当「额度 0」——
            // 只有列表里有带 quota 的条目才算得出真实余额；否则 -1（额度未知/不限）
            long remaining = -1;
            boolean sawQuota = false;
            if (packs != null) {
                long sum = 0;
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
                    sawQuota = true;
                    JSONObject usageObj = pack.getJSONObject("usage");
                    if (usageObj == null) usageObj = pack.getJSONObject("Usage");
                    long used = usageObj == null ? 0 : usageObj.getLongValue("credits_amount");
                    if (used <= 0 && usageObj != null) used = usageObj.getLongValue("CreditsAmount");
                    sum += limit - used;
                }
                if (sawQuota) remaining = sum;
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
        // 企业槽：现状全部字段（顶层保留 = 企业槽值，兼容现有前端）
        Map<String, Object> ent = new LinkedHashMap<>();
        TraeCredentialStore.Credential c = null;
        try {
            c = credential(Slot.ENTERPRISE);
        } catch (Exception ignore) {
        }
        ent.put("signedIn", c != null);
        if (c != null) {
            ent.put("user", c.nickname.isEmpty() ? c.uid : c.nickname);
            ent.put("uid", c.uid);
            ent.put("enterpriseId", c.enterpriseId);
            ent.put("phone", c.phone);
            ent.put("email", c.email);
            ent.put("expiresAtMs", c.expiresAtMs);
            ent.put("usable", c.expiresAtMs <= 0 || c.expiresAtMs > System.currentTimeMillis());
            ent.put("refreshable", c.refreshable() && !c.refreshToken.startsWith("eyJ"));
        }
        ent.put("refreshTokenDead", refreshTokenDead(Slot.ENTERPRISE));
        if (!lastRefreshError(Slot.ENTERPRISE).isEmpty()) {
            ent.put("refreshError", lastRefreshError(Slot.ENTERPRISE));
        }
        long[] u = usage();
        ent.put("credits", u[0]);
        try {
            CheckinStatus cs = checkinStatus(Slot.ENTERPRISE);
            Map<String, Object> ck = new LinkedHashMap<>();
            ck.put("enabled", cs.enabled);
            ck.put("checkedIn", cs.checkedIn);
            ck.put("dailyCredit", cs.dailyCredit);
            ent.put("checkin", ck);
        } catch (Exception e) {
            ent.put("checkin", java.util.Collections.singletonMap("message",
                    TraeCredentialStore.brief(e.getMessage())));
        }
        out.putAll(ent);
        out.put("enterprise", ent);
        out.put("personal", personalStatus());
        return out;
    }

    /** 个人槽状态子表：无凭据时 signedIn=false（无凭据相关字段）。额度/签到实时查询（2026-12-25 起个人版也查 ide_user_ent_usage） */
    private Map<String, Object> personalStatus() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("enabled", personalEnabled);
        TraeCredentialStore.Credential pc = null;
        if (personalEnabled) {
            try {
                pc = credential(Slot.PERSONAL);
            } catch (Exception ignore) {
            }
        }
        p.put("signedIn", pc != null);
        if (pc != null) {
            p.put("user", pc.nickname.isEmpty() ? pc.uid : pc.nickname);
            p.put("uid", pc.uid);
            p.put("expiresAtMs", pc.expiresAtMs);
            p.put("usable", pc.expiresAtMs <= 0 || pc.expiresAtMs > System.currentTimeMillis());
            p.put("refreshable", pc.refreshable() && !pc.refreshToken.startsWith("eyJ"));
            // 额度：个人版同一端点（api.trae.cn/ide_user_ent_usage）实测可用（2026-12-25，
            // 返回 新用户福利/每月登录赠送 资源包），headers 用 checkinHeaders 形态而非 soloHeaders
            p.put("credits", personalUsage());
        }
        p.put("refreshTokenDead", refreshTokenDead(Slot.PERSONAL));
        if (!lastRefreshError(Slot.PERSONAL).isEmpty()) {
            p.put("refreshError", lastRefreshError(Slot.PERSONAL));
        }
        // 签到：无凭据时 guarded 跳过
        Map<String, Object> ck = new LinkedHashMap<>();
        if (pc != null) {
            try {
                CheckinStatus cs = checkinStatus(Slot.PERSONAL);
                ck.put("enabled", cs.enabled);
                ck.put("checkedIn", cs.checkedIn);
                ck.put("dailyCredit", cs.dailyCredit);
            } catch (Exception e) {
                ck = new LinkedHashMap<>();
                ck.put("message", TraeCredentialStore.brief(e.getMessage()));
            }
        }
        p.put("checkin", ck);
        return p;
    }

    /**
     * 个人版资源包余额（[remaining, -1]；失败 [-1,-1]）：与企业同端点
     * {UG_HOST}{ENT_USAGE_PATH}，但 headers 用 checkinHeaders（真 IDE 市场头形态——
     * soloHeaders 的伪造 0.1.52 mac 指纹对个人版账号实测不适用）。不缓存（管理页点开才查）。
     */
    private long personalUsage() {
        try {
            TraeCredentialStore.Credential c = credential(Slot.PERSONAL);
            if (c == null) return -1;
            JSONObject body = new JSONObject();
            body.put("require_usage", true);
            body.put("req_source", 2);
            JSONObject resp = postJson(UG_HOST + ENT_USAGE_PATH, body, checkinHeaders(c));
            JSONArray packs = resp == null ? null
                    : resp.getJSONArray("user_entitlement_pack_list") != null
                    ? resp.getJSONArray("user_entitlement_pack_list")
                    : resp.getJSONArray("UserEntitlementPackList");
            long remaining = -1;
            boolean sawQuota = false;
            if (packs != null) {
                long sum = 0;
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
                    sawQuota = true;
                    JSONObject usageObj = pack.getJSONObject("usage");
                    if (usageObj == null) usageObj = pack.getJSONObject("Usage");
                    long used = usageObj == null ? 0 : usageObj.getLongValue("credits_amount");
                    if (used <= 0 && usageObj != null) used = usageObj.getLongValue("CreditsAmount");
                    sum += limit - used;
                }
                if (sawQuota) remaining = sum;
            }
            return remaining;
        } catch (Exception e) {
            log.warn("[TRAE] 个人版余额查询失败：{}", TraeCredentialStore.brief(e.getMessage()));
            return -1;
        }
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
                throw new IllegalStateException("凭据已被上游拒绝（HTTP " + resp.code() + "），请重新粘贴");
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

    static String text(JSONObject o, String... keys) {
        for (String k : keys) {
            if (o == null) continue;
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

    /** JWT exp 解析（payload.exp 秒）；解析失败 0 */
    static long jwtExpMs(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) return 0;
            JSONObject payload = JSON.parseObject(new String(
                    java.util.Base64.getUrlDecoder().decode(padBase64(parts[1])),
                    java.nio.charset.StandardCharsets.UTF_8));
            long exp = payload.getLongValue("exp");
            return exp > 0 ? (exp > 1_000_000_000_000L ? exp : exp * 1000L) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    static String padBase64(String s) {
        int rem = s.length() % 4;
        return rem == 0 ? s : s + "====".substring(rem);
    }

    /** URL query 参数解码 */
    static String queryParam(String query, String key) {
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                try {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return "";
                }
            }
        }
        return "";
    }

    /** 粘贴的 JSON 参数（可能整体 URL 编码过） */
    static JSONObject jsonParam(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String s = raw.trim();
        JSONObject parsed = tryJson(s);
        if (parsed == null && s.contains("%")) {
            try {
                parsed = tryJson(java.net.URLDecoder.decode(s, "UTF-8"));
            } catch (Exception ignore) {
            }
        }
        return parsed;
    }

    private static JSONObject tryJson(String s) {
        if (s == null || !s.startsWith("{")) return null;
        try {
            return JSON.parseObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /* ==================== 每日签到领 credits ==================== */

    /** sha256("salt:uid" + counter BE4) 流式字节流（xdpool seededStream 复刻） */
    private static byte[] seededStream(String uid, String salt, int nbytes) {
        byte[] prefix = (salt + ":" + uid).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(nbytes);
        int counter = 0;
        while (out.size() < nbytes) {
            java.security.MessageDigest h;
            try {
                h = java.security.MessageDigest.getInstance("SHA-256");
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
            h.update(prefix);
            h.update(new byte[]{(byte) (counter >>> 24), (byte) (counter >>> 16), (byte) (counter >>> 8), (byte) counter});
            byte[] d = h.digest();
            out.write(d, 0, Math.min(d.length, nbytes - out.size()));
            counter++;
        }
        return out.toByteArray();
    }

    /** X-Market-User-Id：流式 16B 派生 + uuid v4 位标记（xdpool deriveMarketUserId 复刻） */
    private static String deriveMarketUserId(String uid) {
        byte[] bs = seededStream(uid, "market", 16);
        bs[6] = (byte) ((bs[6] & 0x0f) | 0x40);
        bs[8] = (byte) ((bs[8] & 0x3f) | 0x80);
        StringBuilder hex = new StringBuilder(32);
        for (byte b : bs) hex.append(String.format("%02x", b));
        return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16)
                + "-" + hex.substring(16, 20) + "-" + hex.substring(20, 32);
    }

    /** Vscode-Sessionid：32B 流式派生 64 hex（xdpool deriveSessionId 复刻） */
    private static String deriveSessionId(String uid) {
        byte[] bs = seededStream(uid, "sess", 32);
        StringBuilder hex = new StringBuilder(64);
        for (byte b : bs) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    /** 签到头表（照 xdpool traeCheckinHeaders：市场/追踪头齐备，缺头时 claim 报 9004） */
    static Map<String, String> checkinHeaders(TraeCredentialStore.Credential c) {
        String uid = c.uid == null ? "" : c.uid;
        Map<String, String> h = new java.util.LinkedHashMap<>();
        h.put("Accept", "*/*");
        h.put("Accept-Language", "zh-CN");
        h.put("User-Agent", "VSCode 1.107.1 (TRAE SOLO CN)");
        h.put("Authorization", "Cloud-IDE-JWT " + c.accessToken);
        h.put("X-Market-Client-Id", "VSCode 1.107.1");
        h.put("X-Market-User-Id", deriveMarketUserId(uid));
        h.put("X-User-Region", "CN");
        h.put("X-Device-Id", c.deviceId);
        h.put("X-Lgw-Req-Sdk-Type", "3");
        h.put("Package-Type", "stable_cn");
        h.put("X-Lscbd-Aid", "787976");
        h.put("X-Lscbd-Platform", "windows");
        h.put("App-Version", IDE_VERSION);
        h.put("X-Tt-Trace-Id", "00-" + java.util.UUID.randomUUID().toString().replace("-", "") + "-01");
        h.put("Vscode-Sessionid", deriveSessionId(uid));
        h.put("X-Request-Id", java.util.UUID.randomUUID().toString());
        h.put("Sec-Fetch-Dest", "empty");
        h.put("Sec-Fetch-Mode", "no-cors");
        h.put("Sec-Fetch-Site", "none");
        return h;
    }

    public static class CheckinStatus {
        public boolean enabled;
        public boolean checkedIn;
        public long dailyCredit;
        public long extraCredits;
    }

    /** 查签到状态（企业槽；enable/checked_in/daily credits）；HTTP 异常抛出由调用方兜 */
    public synchronized CheckinStatus checkinStatus() {
        return checkinStatus(Slot.ENTERPRISE);
    }

    /** 查指定槽位签到状态（enable/checked_in/daily credits）；HTTP 异常抛出由调用方兜 */
    public synchronized CheckinStatus checkinStatus(Slot slot) {
        TraeCredentialStore.Credential c = credential(slot);
        JSONObject resp = postJson(UG_HOST + CHECKIN_STATUS_PATH, new JSONObject(), checkinHeaders(c));
        CheckinStatus s = new CheckinStatus();
        s.enabled = Boolean.TRUE.equals(resp.getBoolean("enable"));
        s.checkedIn = Boolean.TRUE.equals(resp.getBoolean("checked_in"));
        s.dailyCredit = resp.getLongValue("credits");
        s.extraCredits = resp.getLongValue("extra_credits");
        return s;
    }

    /** 领取当日签到奖励（企业槽）；返回 {ok, code, message}，网络/HTTP 失败归 ok=false 不抛 */
    public synchronized Map<String, Object> checkinClaim() {
        return checkinClaim(Slot.ENTERPRISE);
    }

    /** 领取指定槽位当日签到奖励；返回 {ok, code, message}，网络/HTTP 失败归 ok=false 不抛 */
    public synchronized Map<String, Object> checkinClaim(Slot slot) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("ok", false);
        try {
            TraeCredentialStore.Credential c = credential(slot);
            JSONObject resp = postJson(UG_HOST + CHECKIN_CLAIM_PATH, new JSONObject(), checkinHeaders(c));
            int code = resp.getIntValue("code");
            out.put("code", code);
            out.put("message", resp.getString("message"));
            out.put("ok", code == 0);
        } catch (IllegalStateException e) {
            out.put("message", e.getMessage());
        } catch (Exception e) {
            out.put("message", TraeCredentialStore.brief(e.getMessage()));
        }
        return out;
    }
}
