package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TRAE 凭据落盘：{@code data/trae/credential.json}（企业槽）/ {@code data/trae/credential-personal.json}
 * （个人槽）。手动粘贴 refresh_token，wxyd 自行 Exchange 换取 access_token。
 * 结构与 Qoder device-auth.json 同模式（version/savedAtMs/payload）。
 * <p>
 * machineId / deviceId 首次生成后永久复用（设备指纹漂移是上游风控信号，绝不轮换）。
 * refresh_token 属于秘密：本类所有日志不含任何 token 值。
 */
@Slf4j
public final class TraeCredentialStore {

    /** 企业槽凭据文件（既有默认） */
    public static final String DEFAULT_FILE = "credential.json";
    /** 个人槽凭据文件（个人账号，后续任务使用） */
    public static final String PERSONAL_FILE = "credential-personal.json";

    private TraeCredentialStore() {
    }

    /** 当前凭据（内存态，由 TraeClient 组装） */
    public static class Credential {
        public String accessToken = "";
        public String refreshToken = "";
        public long expiresAtMs;
        public String uid = "";
        public String nickname = "";
        public String enterpriseId = "";
        public String phone = "";
        public String email = "";
        public String machineId = "";
        public String deviceId = "";
        /**
         * 个人版 RT 绑定的 client_id（2026-12-25 起）：旧伪造 IDE=CLIENT_ID(en1oxy7wnw8j9n)，
         * 新版真 IDE（3.4.x PKCE 流）= ono9krqynydwx5。Exchange/续期必须用签发 RT 的同一
         * client，否则报 refresh token is not matched to the client。空 = 兼容旧凭据（用 CLIENT_ID）。
         */
        public String clientId = "";

        public boolean refreshable() {
            return refreshToken != null && !refreshToken.isEmpty();
        }
    }

    static Path storePath() {
        return storePath(DEFAULT_FILE);
    }

    /** 指定槽位文件路径（data/trae/{fileName}）；企业槽 = credential.json，个人槽 = credential-personal.json */
    static Path storePath(String fileName) {
        return Paths.get(System.getProperty("user.dir"), "data", "trae", fileName);
    }

    /**
     * 原子写凭据 payload（machineId/deviceId 缺失时首次生成并固定）。
     * <p>
     * 设备形状对齐 Trae CN 官方客户端（xdpool #278，2026-12-12 实测）：**64 hex machine_id
     * + 15 位首位非 0 的数字 device_id**。旧形状（32 hex/32 hex）注册的账号在明文与加密两条
     * 路径下调 llm_utils_chat 都会被 4011 拦（ABNORMAL_ACCOUNT_LIMIT）。已存的旧形状凭证
     * **不原地改绑**——换 device_id 会让旧 token 报 1001，由用户重新粘贴凭据自然换成新形状。
     */
    public static synchronized void save(JSONObject payload) {
        save(DEFAULT_FILE, payload);
    }

    /** 带槽位文件名的保存重载；merge 语义与单参版一致（不覆盖已存在的 machineId/deviceId） */
    public static synchronized void save(String fileName, JSONObject payload) {
        try {
            if (isBlank(payload.getString("machineId"))) payload.put("machineId", randomHex(64));
            if (isBlank(payload.getString("deviceId"))) payload.put("deviceId", randomDeviceId15());
            JSONObject doc = new JSONObject();
            doc.put("version", 1);
            doc.put("savedAtMs", System.currentTimeMillis());
            doc.put("payload", payload);
            Path p = storePath(fileName);
            Files.createDirectories(p.getParent());
            Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
            Files.write(tmp, doc.toJSONString().getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            throw new IllegalStateException("TRAE 凭据保存失败：" + brief(e.getMessage()), e);
        }
    }

    /** 读凭据 payload（无文件/坏文件返回 null） */
    public static synchronized JSONObject load() {
        return load(DEFAULT_FILE);
    }

    /** 带槽位文件名的读取重载（无文件/坏文件返回 null） */
    public static synchronized JSONObject load(String fileName) {
        try {
            Path p = storePath(fileName);
            if (!Files.exists(p)) return null;
            JSONObject doc = JSONObject.parseObject(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
            return doc == null ? null : doc.getJSONObject("payload");
        } catch (Exception e) {
            log.warn("[TRAE] 读取凭据文件失败：{}", brief(e.getMessage()));
            return null;
        }
    }

    /** payload → Credential；expires_at 兼容三种形态（epoch ms > 1e12 / epoch 秒 / ISO 字符串） */
    public static Credential fromPayload(JSONObject p) {
        if (p == null) return null;
        Credential c = new Credential();
        c.accessToken = text(p, "access_token");
        c.refreshToken = text(p, "refresh_token");
        c.expiresAtMs = expiresAtMs(p);
        c.uid = text(p, "uid");
        c.nickname = text(p, "nickname");
        c.enterpriseId = text(p, "enterprise_id");
        c.phone = text(p, "phone");
        c.email = text(p, "email");
        c.machineId = text(p, "machineId");
        c.deviceId = text(p, "deviceId");
        c.clientId = text(p, "clientId");
        return c;
    }

    /** Credential → payload（保存/merge 用） */
    public static JSONObject toPayload(Credential c) {
        JSONObject p = new JSONObject();
        p.put("access_token", c.accessToken);
        p.put("refresh_token", c.refreshToken);
        p.put("expires_at", c.expiresAtMs);
        p.put("uid", c.uid);
        p.put("nickname", c.nickname);
        p.put("enterprise_id", c.enterpriseId);
        if (!isBlank(c.phone)) p.put("phone", c.phone);
        if (!isBlank(c.email)) p.put("email", c.email);
        p.put("machineId", c.machineId);
        p.put("deviceId", c.deviceId);
        if (!isBlank(c.clientId)) p.put("clientId", c.clientId);
        return p;
    }

    static long expiresAtMs(JSONObject p) {
        Object raw = p.get("expires_at");
        if (raw instanceof Number) {
            long v = ((Number) raw).longValue();
            if (v > 0) return v > 1_000_000_000_000L ? v : v * 1000L;
            return 0;
        }
        if (raw instanceof String && !((String) raw).isEmpty()) {
            String s = ((String) raw).trim();
            if (s.matches("\\d+")) {
                long v = Long.parseLong(s);
                return v > 1_000_000_000_000L ? v : v * 1000L;
            }
            try {
                return Instant.parse(s).toEpochMilli();
            } catch (Exception ignore) {
            }
            Matcher m = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})[T ](\\d{2}:\\d{2}:\\d{2})").matcher(s);
            if (m.find()) {
                try {
                    return Instant.parse(m.group(1) + "T" + m.group(2) + "Z").toEpochMilli();
                } catch (Exception ignore) {
                }
            }
        }
        return 0;
    }

    static String randomHex(int n) {
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append("0123456789abcdef".charAt(r.nextInt(16)));
        return sb.toString();
    }

    /** 15 位、首位非 0 的纯数字 device_id（Trae CN 客户端注册形状，xdpool #278） */
    static String randomDeviceId15() {
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder(15);
        sb.append((char) ('1' + r.nextInt(9)));
        for (int i = 0; i < 14; i++) sb.append((char) ('0' + r.nextInt(10)));
        return sb.toString();
    }

    static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    static String text(JSONObject p, String key) {
        String v = p.getString(key);
        return v == null ? "" : v.trim();
    }

    static String brief(String msg) {
        String t = msg == null ? "" : msg.trim();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }
}
