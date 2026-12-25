package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * TraeStorageDecryptService 解密自测。
 * <p>
 * 密文由「照 IDE byteCrypto.js 同一算法的加密器」生成（header AES 变体 +
 * 随机 salt + SHA512 校验段），明文为<b>假凭据</b> JSON——不含任何真实凭据。
 * 加解密双方共享同一套派生常量，roundtrip 通过即证明 Java 解密实现与格式推导一致。
 */
public class TraeStorageDecryptServiceTest {

    /** 明文（假凭据，长度已补至 16 倍数——IDE 加密要求 SHA512(64)+plain 为 16 倍数） */
    private static final String PLAIN_JSON =
            "{\"userId\":\"123\",\"account\":{\"accessToken\":\"AAA\",\"refreshToken\":\"BBB\"}}";

    /** 用同一算法加密出的密文（salt 随机，每次生成测试都有效） */
    private static String encryptForTest(String plain) throws Exception {
        byte[] salt = new byte[32];
        new java.security.SecureRandom().nextBytes(salt);
        java.security.MessageDigest sha512 = java.security.MessageDigest.getInstance("SHA-512");
        byte[] h1 = sha512.digest(salt);
        int[] x = TraeStorageDecryptService.xorTableForTest();
        byte[] mixed = new byte[128];
        System.arraycopy(h1, 0, mixed, 0, 64);
        for (int i = 0; i < 64; i++) mixed[64 + i] = (byte) x[i];
        byte[] h2 = sha512.digest(mixed);
        byte[] plainBytes = plain.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        // IDE 实际加密：PKCS7 padding（WebCrypto decrypt 默认去除后校验）
        byte[] blk = new byte[64 + plainBytes.length];
        System.arraycopy(sha512.digest(plainBytes), 0, blk, 0, 64);
        System.arraycopy(plainBytes, 0, blk, 64, plainBytes.length);
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(h2, 0, 16, "AES"),
                new javax.crypto.spec.IvParameterSpec(h2, 16, 16));
        byte[] ct = c.doFinal(blk);
        byte[] out = new byte[6 + 32 + ct.length];
        out[0] = 116; out[1] = 99; out[2] = 5; out[3] = 16; out[4] = 0; out[5] = 0;
        System.arraycopy(salt, 0, out, 6, 32);
        System.arraycopy(ct, 0, out, 38, ct.length);
        return java.util.Base64.getEncoder().encodeToString(out);
    }

    @Test
    public void decryptRoundtrip() throws Exception {
        String cipher = encryptForTest(PLAIN_JSON);
        String plain = TraeStorageDecryptService.decrypt(cipher);
        assertNotNull("解密返回 null（SHA512 校验不过）", plain);
        assertEquals(PLAIN_JSON, plain.trim());
    }

    @Test
    public void decryptRejectsTamperedCiphertext() throws Exception {
        String cipher = encryptForTest(PLAIN_JSON);
        byte[] raw = java.util.Base64.getDecoder().decode(cipher);
        raw[raw.length - 1] ^= 0x01;                       // 篡改最后 1 字节
        String tampered = java.util.Base64.getEncoder().encodeToString(raw);
        // PKCS7 下篡改可能炸 BadPaddingException（实现归一为 null）或落在 SHA512 校验失败——两种都必须拒绝
        try {
            assertNull("被篡改密文应校验失败返回 null", TraeStorageDecryptService.decrypt(tampered));
        } catch (IllegalStateException e) {
            // 归一前的解密异常同样视为拒绝（实现内已 catch，此分支防御性保留）
        }
    }

    @Test
    public void decryptRejectsBadMagic() {
        try {
            TraeStorageDecryptService.decrypt(java.util.Base64.getEncoder().encodeToString(
                    new byte[64]));
            fail("应抛 magic 不匹配");
        } catch (Exception e) {
            assertTrue(e.getMessage().contains("格式"));
        }
    }

    @Test
    public void extractRejectsJsonWithoutAuthKey() {
        TraeStorageDecryptService s = new TraeStorageDecryptService();
        try {
            s.extractCloudideAuth("{\"foo\":\"bar\"}");
            fail("应报没有 iCubeAuthInfo");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("iCubeAuthInfo"));
        }
    }

    @Test
    public void extractTokensReadsTopLevelFields() {
        TraeStorageDecryptService s = new TraeStorageDecryptService();
        // 实测明文形态：顶层扁平 {token, refreshToken, userId, account{...}}
        JSONObject userInfo = new JSONObject();
        userInfo.put("userId", "42");
        userInfo.put("token", "eyJabc.def.ghi");
        userInfo.put("refreshToken", "RT-XYZ");
        userInfo.put("account", new JSONObject());
        JSONObject tokens = s.extractTokens(userInfo);
        assertEquals("42", tokens.getString("userId"));
        assertEquals("RT-XYZ", tokens.getString("refreshToken"));
        assertEquals("eyJabc.def.ghi", tokens.getString("accessToken"));
    }
}
