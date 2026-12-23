package com.cyz.wbgateway.pool;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 池内账号：凭据 + 容错状态（照 xdpool WorkBuddyAccount 的冷却语义）。
 */
@Data
public class WbPoolAccount {

    private String id;
    private String label;
    private WbPoolCredential credential;
    /**
     * 同一账号的备用凭据：同一个人的桌面 App 与浏览器登录会各产出一份，去重后仍全部保留。
     * 主凭据被上游判死（401/刷新失败）时轮换到下一份，判死不再等于整个账号不能用。
     */
    private List<WbPoolCredential> alternates = new ArrayList<>();
    /** 账号级冷却截止（积分耗尽等，无模型维度时用） */
    private long cooldownUntilMs;
    /** 按模型冷却：上游限流是模型级的（"可切换其他模型继续使用"） */
    private Map<String, Long> modelCooldowns = new LinkedHashMap<>();
    private int rateLimitHits;
    /** 上游拒绝登录态（401/403）后的长冷却；重新登录/刷新成功才清除 */
    private long credentialDeadUntilMs;
    private long lastSuccessAtMs;
    private String lastError;
    /** 管理员开关：false = 模型调用不再使用该账号（仅影响 pick()，展示/积分查询不受影响） */
    private boolean enabled = true;
    /** 上游明确撤销的 refreshToken 摘要（SHA-256 hex）：仅换入新 refreshToken 自动解除，落盘持久化 */
    private String revokedRefreshSha256;

    public boolean refreshRevoked() {
        String digest = revokedRefreshSha256;
        return digest != null && !digest.isEmpty()
                && credential != null && credential.getRefreshToken() != null
                && !credential.getRefreshToken().isEmpty()
                && digest.equals(sha256Hex(credential.getRefreshToken()));
    }

    private static String sha256Hex(String s) {
        try {
            byte[] b = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(b.length * 2);
            for (byte x : b) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 主凭据 + 备用凭据（主在前） */
    public List<WbPoolCredential> allCredentials() {
        List<WbPoolCredential> all = new ArrayList<>();
        if (credential != null) all.add(credential);
        if (alternates != null) {
            for (WbPoolCredential c : alternates) if (c != null) all.add(c);
        }
        return all;
    }

    public boolean available(long now, String model) {
        if (!enabled) return false;
        if (credentialDeadUntilMs > now || cooldownUntilMs > now || refreshRevoked()) return false;
        Long until = modelCooldowns.get(model);
        return until == null || until <= now;
    }
}