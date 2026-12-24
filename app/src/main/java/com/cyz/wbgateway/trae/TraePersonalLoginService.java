package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TRAE 个人版扫码登录：登录 URL 构造（照 xdpool buildTraeLoginURL 参数全表）、
 * state 注册/校验（10 分钟有效、单次消费）、回调解析（照 xdpool parseTraeCallbackDetailed）。
 * <p>
 * state 无法依赖 TRAE 回调自带（TRAE 不回显我们的参数），因此在登录 URL 的
 * auth_callback_url 里预置 {@code &state=<32hex>}——TRAE 会把它的回调参数追加到
 * 我们的 redirect URL 之后，state 随原 query 一起回来，consumeCallback 据此校验。
 * <p>
 * 回调 query 含 token 等秘密：本类所有日志不含 query 内容；错误消息也不回显 query 片段。
 */
@Component
public class TraePersonalLoginService {

    /** state 有效期（毫秒）：10 分钟 */
    static final long STATE_TTL_MS = 10 * 60 * 1000L;

    private static final String CONSOLE_HOST = "https://www.trae.cn";
    private static final String PLUGIN_VERSION = "2.3.62834";

    @Autowired
    private TraeClient traeClient;

    /** 个人版扫码回调基址（对外可达地址）；留空禁用扫码登录，仅粘贴降级 */
    @Value("${wxyd.trae.personal.callback-base-url:}")
    private String callbackBaseUrl;

    /** state → 过期时间戳（now + 10min）；成功消费即移除（单次有效） */
    private final Map<String, Long> pendingStates = new ConcurrentHashMap<>();

    /**
     * 发起扫码登录：复用/生成个人槽设备指纹并立即落盘（指纹先于凭据），生成 state 注册，
     * 返回 TRAE 授权页登录 URL。
     */
    public synchronized String startLogin() {
        if (callbackBaseUrl == null || callbackBaseUrl.trim().isEmpty()) {
            throw new IllegalStateException("未配置回调地址（wxyd.trae.personal.callback-base-url），扫码登录不可用，请使用粘贴降级");
        }
        String base = callbackBaseUrl.trim();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);

        // 指纹先落盘（save 的 merge 语义保证已存在的 machineId/deviceId 不被覆盖）
        JSONObject personal = TraeCredentialStore.load(TraeCredentialStore.PERSONAL_FILE);
        if (personal == null || TraeCredentialStore.isBlank(personal.getString("machineId"))
                || TraeCredentialStore.isBlank(personal.getString("deviceId"))) {
            JSONObject fingerprint = new JSONObject();
            if (personal != null) {
                fingerprint.put("machineId", personal.getString("machineId"));
                fingerprint.put("deviceId", personal.getString("deviceId"));
            }
            TraeCredentialStore.save(TraeCredentialStore.PERSONAL_FILE, fingerprint);
            personal = TraeCredentialStore.load(TraeCredentialStore.PERSONAL_FILE);
        }
        String machineId = personal.getString("machineId");
        String deviceId = personal.getString("deviceId");

        String state = randomHex32();
        pendingStates.put(state, System.currentTimeMillis() + STATE_TTL_MS);
        sweepExpiredStates();

        String callbackUrl = base + "/gateway/admin/trae/personal/callback?state=" + state;
        return buildLoginUrl(machineId, deviceId, callbackUrl);
    }

    /**
     * 消费扫码回调：取 query 的 state 校验（存在/未过期，成功即移除=单次消费），
     * 再用 {@link #parseTraeCallback} 解析（RT/userJwt.Token/userInfo/PKCE 拒绝），
     * 解析结果交给 {@link TraeClient} 直接落个人槽（RT → 个人版 Exchange；仅 Token → JWT 直用）。
     * 解析只做一次（回调路径不走 {@link TraeClient#exchangePersonalInput} 的粘贴降级解析）。
     * 失败时抛 IllegalStateException，消息不含 query 内容。
     */
    public synchronized TraeCredentialStore.Credential consumeCallback(String url) {
        String state = stateFromQuery(url);
        if (state.isEmpty()) {
            throw new IllegalStateException("回调缺少 state 参数，无法确认授权请求");
        }
        Long expiry = pendingStates.remove(state);
        if (expiry == null) {
            throw new IllegalStateException("state 无效或已消费，请重新发起扫码登录");
        }
        if (expiry < System.currentTimeMillis()) {
            throw new IllegalStateException("state 已过期，请重新发起扫码登录");
        }
        // 单一解析：parseTraeCallback 校验 + 提取，直接落个人槽（不做粘贴降级的企业 Exchange 试探）
        JSONObject parsed = parseTraeCallback(url);
        return traeClient.ingestPersonalParsed(parsed.getString("refreshToken"),
                parsed.getString("accessToken"), parsed.getString("uid"), parsed.getString("nickname"));
    }

    /** 从回调 URL 提取 state 参数值（原样，不回显到日志/异常） */
    private static String stateFromQuery(String url) {
        if (url == null) return "";
        String q = url;
        int hash = q.indexOf('#');
        if (hash >= 0) q = q.substring(0, hash);
        int qm = q.indexOf('?');
        if (qm < 0) return "";
        q = q.substring(qm + 1);
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals("state")) {
                try {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return "";
                }
            }
        }
        return "";
    }

    /** 清理过期 state（防 map 无限增长；synchronized 调用） */
    private void sweepExpiredStates() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Long>> it = pendingStates.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue() < now) it.remove();
        }
    }

    /* ==================== 回调解析（照 xdpool parseTraeCallbackDetailed） ==================== */

    /**
     * 解析回调 URL：query 解析 refreshToken / userJwt({Token,RefreshToken}) / userInfo
     * ({UserID,ScreenName,TenantID})；refreshToken 缺失用 userJwt.RefreshToken 兜底，
     * userJwt.Token 仅在无 refreshToken 时作为 accessToken。authCode 候选链照 xdpool
     * （code / authCode / authCodeInfo.code / authCodeInfo.authCode / 原始 authCodeInfo）。
     * <p>
     * 返回 payload：refreshToken/accessToken/uid/nickname/enterpriseId/state。
     * 无 RT 无 Token → IllegalStateException；仅 authCode → PKCE 拒绝。
     */
    public static JSONObject parseTraeCallback(String rawUrl) {
        String query;
        try {
            java.net.URI uri = java.net.URI.create(rawUrl != null && rawUrl.startsWith("http")
                    ? rawUrl : "http://127.0.0.1" + (rawUrl == null ? "" : rawUrl));
            query = uri.getQuery() == null ? "" : uri.getQuery();
        } catch (Exception e) {
            throw new IllegalStateException("回调 URL 无法解析");
        }

        JSONObject userInfo = jsonParam(TraeClient.queryParam(query, "userInfo"));
        JSONObject userJwt = jsonParam(TraeClient.queryParam(query, "userJwt"));
        String refreshToken = TraeClient.queryParam(query, "refreshToken");

        String uid = jsonString(userInfo, "UserID");
        String nicknameRaw = jsonString(userInfo, "ScreenName");
        String enterpriseId = jsonString(userInfo, "TenantID");
        String jwtToken = jsonString(userJwt, "Token");
        String jwtRefresh = jsonString(userJwt, "RefreshToken");
        if (refreshToken.isEmpty()) refreshToken = jwtRefresh;

        // state 是我们预置在 redirect URL 上的，随回调一起回来，原样透传（不参与校验结果）
        String state = TraeClient.queryParam(query, "state");

        JSONObject authCodeInfo = jsonParam(TraeClient.queryParam(query, "authCodeInfo"));
        String[] authCodeCandidates = {
                TraeClient.queryParam(query, "code"),
                TraeClient.queryParam(query, "authCode"),
                jsonString(authCodeInfo, "code"),
                jsonString(authCodeInfo, "authCode"),
                // authCodeInfo 为纯 code 字符串（非 JSON）时 jsonParam 解不出，原始值兜底
                TraeClient.queryParam(query, "authCodeInfo")
        };
        String authCode = "";
        for (String c : authCodeCandidates) {
            if (c != null && !c.trim().isEmpty()) {
                authCode = c.trim();
                break;
            }
        }

        if (!authCode.isEmpty() && refreshToken.isEmpty() && jwtToken.isEmpty()) {
            throw new IllegalStateException("上游返回了 PKCE 授权码（code/authCodeInfo），本实现不支持该流程");
        }
        if (refreshToken.isEmpty() && jwtToken.isEmpty()) {
            throw new IllegalStateException("回调未携带 refreshToken / userJwt.Token");
        }

        JSONObject out = new JSONObject();
        out.put("refreshToken", refreshToken);
        // 仅在「无 refreshToken」时才用 userJwt.Token 兜底（xdpool login.sh 语义）
        out.put("accessToken", refreshToken.isEmpty() ? jwtToken : "");
        out.put("uid", uid);
        out.put("nickname", fixNicknameMojibake(nicknameRaw, uid));
        out.put("enterpriseId", enterpriseId);
        out.put("state", state);
        return out;
    }

    /** JSON 参数解析（可能整体 URL 编码过）；复用 TraeClient 既有实现 */
    private static JSONObject jsonParam(String raw) {
        return TraeClient.jsonParam(raw);
    }

    private static String jsonString(JSONObject source, String key) {
        if (source == null) return "";
        String v = source.getString(key);
        return v == null ? "" : v.trim();
    }

    /**
     * 昵称 latin1 乱码修复（照 xdpool fixNicknameMojibake）：latin1 重解码为 UTF-8 成功
     * 且无替换符/控制符则采用；否则昵称不含中文时用「用户+uid 后 4 位」兜底。
     */
    static String fixNicknameMojibake(String raw, String uid) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            // latin1 → utf8：把 latin1 字节按 UTF-8 解
            byte[] bytes = new byte[raw.length()];
            boolean latin1Safe = true;
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c > 255) {
                    latin1Safe = false;
                    break;
                }
                bytes[i] = (byte) c;
            }
            if (latin1Safe) {
                String fixed = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                boolean ok = !fixed.isEmpty() && !fixed.contains("\uFFFD");
                if (ok) {
                    for (int i = 0; i < fixed.length(); i++) {
                        if (fixed.charAt(i) < 32) {
                            ok = false;
                            break;
                        }
                    }
                }
                if (ok) return fixed;
            }
        } catch (Exception ignore) {
        }
        if (!raw.matches(".*[\\u4e00-\\u9fff].*")) {
            String tail = uid.length() >= 4 ? uid.substring(uid.length() - 4) : uid;
            return "用户" + tail;
        }
        return raw;
    }

    /* ==================== 登录 URL 构造（照 xdpool buildTraeLoginURL 参数全表） ==================== */

    /**
     * 构造 TRAE 授权页登录 URL。参数全表照 xdpool buildTraeLoginURL：
     * login_version/auth_from/login_channel/plugin_version/auth_type/client_id/redirect/
     * login_trace_id/auth_callback_url/machine_id/device_id/x_device_id/x_machine_id/
     * x_device_brand/x_device_type/x_os_version/x_app_version/x_app_type。
     */
    static String buildLoginUrl(String machineId, String deviceId, String callbackUrl) {
        String traceId = machineTraceId(machineId, deviceId);
        StringBuilder sb = new StringBuilder(CONSOLE_HOST).append("/authorization?");
        appendParam(sb, "login_version", "1");
        appendParam(sb, "auth_from", "solo");
        appendParam(sb, "login_channel", "native_ide");
        appendParam(sb, "plugin_version", PLUGIN_VERSION);
        appendParam(sb, "auth_type", "local");
        appendParam(sb, "client_id", TraeClient.CLIENT_ID);
        appendParam(sb, "redirect", "0");
        appendParam(sb, "login_trace_id", traceId);
        appendParam(sb, "auth_callback_url", callbackUrl);
        appendParam(sb, "machine_id", machineId);
        appendParam(sb, "device_id", deviceId);
        appendParam(sb, "x_device_id", deviceId);
        appendParam(sb, "x_machine_id", machineId);
        appendParam(sb, "x_device_brand", "PC");
        appendParam(sb, "x_device_type", "PC");
        appendParam(sb, "x_os_version", "1.0");
        appendParam(sb, "x_app_version", TraeClient.IDE_VERSION);
        appendParam(sb, "x_app_type", "stable");
        return sb.toString();
    }

    private static void appendParam(StringBuilder sb, String key, String value) {
        if (sb.charAt(sb.length() - 1) != '?') sb.append('&');
        sb.append(key).append('=');
        try {
            sb.append(java.net.URLEncoder.encode(value, "UTF-8"));
        } catch (Exception e) {
            sb.append(value);
        }
    }

    /** login_trace_id = machineId+deviceId 取末 16 位，不足左补 0（照 xdpool machineTraceId） */
    static String machineTraceId(String machineId, String deviceId) {
        String joined = (machineId == null ? "" : machineId) + (deviceId == null ? "" : deviceId);
        return joined.length() >= 16 ? joined.substring(joined.length() - 16)
                : String.format("%16s", joined).replace(' ', '0');
    }

    /** 32 hex 随机 state（SecureRandom） */
    private static String randomHex32() {
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 32; i++) sb.append("0123456789abcdef".charAt(r.nextInt(16)));
        return sb.toString();
    }
}
