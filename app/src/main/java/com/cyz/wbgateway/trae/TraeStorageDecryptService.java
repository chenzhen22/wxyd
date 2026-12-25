package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * TRAE IDE（CN 版，VS Code fork）本地凭据提取：解密
 * {@code %APPDATA%/Trae CN/User/globalStorage/storage.json} 中的
 * {@code iCubeAuthInfo://icube.cloudide} 值，取出 accessToken/refreshToken/userId，
 * 交给 {@link TraeClient#ingestPersonalParsed} 落个人槽（与粘贴降级同一落点）。
 * <p>
 * 加密格式（逆向自 IDE 安装目录 out/main.js 的 out-build/vs/base/common/byteCrypto.js，
 * 2026-12-24 实测确认）：
 * <pre>
 *   base64( header[6] || salt[32] || AES-128-CBC(PKCS7 padding) ciphertext )
 *   header = {116, 99, 5, 16, 0, 0}   —— magic 116,99 + 版本 5(AES) + (16,0,0)
 *   明文块 = SHA512(json)[64] || json || PKCS7 padding
 *   （IDE 用 WebCrypto subtle.decrypt 解密——其默认自动去 padding，校验在去 padding 后做；
 *   encrypt 侧因 NoPadding 限制要求 (64+json) 为 16 倍数，padding 由浏览器自动补）
 *   key/iv 派生 = SHA512( SHA512(salt)[64] || XOR_TABLE[64] )[0..16] / [16..32]
 *   XOR_TABLE(AES) = wge ^ yge（两表常量照抄 byteCrypto.js）
 * </pre>
 * AES_PRIVATE 变体（version=2，header {18,57,32,32,2,3}）同结构，XOR 表不同——本实现
 * 两种都支持，icube.cloudide 实测为 AES 变体。
 * <p>
 * 安全约定：解密结果只在内存中流转给 ingestPersonalParsed；本类不落盘原文、不记日志
 * （日志只打结果与密文长度），入参密文与方法返回的 Credential 之外的一切中间值即弃。
 */
@Component
@Slf4j
public class TraeStorageDecryptService {

    /** AES 变体 XOR 表（byteCrypto.js wge ^ yge） */
    private static final int[] XOR_AES = xorTables(new int[]{
            82, 9, 106, 213, 48, 54, 165, 56, 191, 64, 163, 158, 129, 243, 215, 251,
            124, 227, 57, 130, 155, 47, 255, 135, 52, 142, 67, 68, 196, 222, 233, 203,
            84, 123, 148, 50, 166, 194, 35, 61, 238, 76, 149, 11, 66, 250, 195, 78,
            8, 46, 161, 102, 40, 217, 36, 178, 118, 91, 162, 73, 109, 139, 209, 37
    }, new int[]{
            31, 221, 168, 51, 136, 7, 199, 49, 177, 18, 16, 89, 39, 128, 236, 95,
            96, 81, 127, 169, 25, 181, 74, 13, 45, 229, 122, 159, 147, 201, 156, 239,
            160, 224, 59, 77, 174, 42, 245, 176, 200, 235, 187, 60, 131, 83, 153, 97,
            23, 43, 4, 126, 186, 119, 214, 38, 225, 105, 20, 99, 85, 33, 12, 125
    });

    /** AES_PRIVATE 变体 XOR 表（byteCrypto.js gge ^ vge） */
    private static final int[] XOR_AES_PRIVATE = xorTables(new int[]{
            191, 192, 216, 250, 122, 246, 220, 97, 31, 254, 98, 27, 8, 72, 71, 176,
            135, 99, 96, 18, 127, 101, 203, 104, 211, 102, 191, 125, 37, 72, 150, 156,
            51, 229, 121, 35, 17, 153, 141, 177, 110, 131, 150, 128, 172, 255, 254, 6,
            18, 140, 55, 62, 236, 249, 135, 64, 135, 12, 117, 4, 89, 149, 168, 209
    }, new int[]{
            246, 204, 26, 232, 232, 70, 129, 109, 223, 146, 169, 242, 23, 241, 105, 145,
            50, 196, 165, 42, 254, 120, 3, 54, 244, 207, 209, 85, 53, 6, 138, 106,
            175, 148, 31, 204, 186, 186, 165, 182, 87, 142, 49, 10, 39, 110, 26, 154,
            86, 56, 173, 125, 18, 64, 198, 225, 99, 99, 83, 82, 191, 134, 76, 170
    });

    private static final int HEADER_LEN = 6;
    private static final int SALT_LEN = 32;
    private static final int SHA_LEN = 64;

    private static int[] xorTables(int[] a, int[] b) {
        int[] out = new int[a.length];
        for (int i = 0; i < a.length; i++) out[i] = a[i] ^ b[i];
        return out;
    }

    /** 测试专用：AES 变体 XOR 表（自测加密器与实现共用同一派生常量） */
    static int[] xorTableForTest() {
        return XOR_AES;
    }

    /**
     * 解密一段 iCubeAuthInfo 密文（base64）。
     * @return 明文 JSON 字符串；SHA512 校验不过返回 null（调用方按「密文无效」处理）
     */
    static String decrypt(String base64Payload) throws Exception {
        byte[] raw = Base64.getDecoder().decode(base64Payload.trim());
        if (raw.length <= HEADER_LEN + SALT_LEN + SHA_LEN) {
            throw new IllegalStateException("密文过短，不是 iCubeAuthInfo 格式");
        }
        int version = raw[2] & 0xFF;
        int[] xorTable;
        // 照 IDE Jtt 判定：header[0..1]=(116,99) 且 [2..5]=(5,16,0,0) → AES；
        // (18,57) 且 (32,32,2,3) → AES_PRIVATE
        if ((raw[0] & 0xFF) == 116 && (raw[1] & 0xFF) == 99
                && (raw[2] & 0xFF) == 5 && (raw[3] & 0xFF) == 16
                && raw[4] == 0 && raw[5] == 0) {
            xorTable = XOR_AES;
        } else if ((raw[0] & 0xFF) == 18 && (raw[1] & 0xFF) == 57
                && (raw[2] & 0xFF) == 32 && (raw[3] & 0xFF) == 32
                && (raw[4] & 0xFF) == 2 && (raw[5] & 0xFF) == 3) {
            xorTable = XOR_AES_PRIVATE;
        } else {
            throw new IllegalStateException("密文头不是 iCubeAuthInfo 已知格式（magic/version 不匹配）");
        }
        byte[] salt = new byte[SALT_LEN];
        System.arraycopy(raw, HEADER_LEN, salt, 0, SALT_LEN);
        byte[] body = new byte[raw.length - HEADER_LEN - SALT_LEN];
        System.arraycopy(raw, HEADER_LEN + SALT_LEN, body, 0, body.length);

        MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
        byte[] h1 = sha512.digest(salt);                       // SHA512(salt) 64B
        byte[] mixed = new byte[128];
        System.arraycopy(h1, 0, mixed, 0, 64);
        for (int i = 0; i < 64; i++) mixed[64 + i] = (byte) xorTable[i];
        byte[] h2 = sha512.digest(mixed);                      // SHA512(SHA512(salt)||XOR)
        SecretKeySpec key = new SecretKeySpec(h2, 0, 16, "AES");
        IvParameterSpec iv = new IvParameterSpec(h2, 16, 16);

        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, key, iv);
        byte[] plainBlock;
        try {
            plainBlock = cipher.doFinal(body);             // JDK PKCS5 等价 PKCS7（16B 块）
        } catch (Exception e) {
            // 密文被篡改/不完整时 padding 校验先炸——按「校验不过」语义归一（IDE 的 WebCrypto
            // 解密失败返回空数组，最终效果同为拒绝）
            return null;
        }

        sha512.update(plainBlock, SHA_LEN, plainBlock.length - SHA_LEN);
        byte[] digest = sha512.digest();        for (int i = 0; i < SHA_LEN; i++) {
            if (digest[i] != plainBlock[i]) return null;       // 校验段不匹配 → 密文无效
        }
        return new String(plainBlock, SHA_LEN, plainBlock.length - SHA_LEN, StandardCharsets.UTF_8);
    }

    /**
     * 从 storage.json 全文提取并解密 {@code iCubeAuthInfo://icube.cloudide}。
     * @param storageJsonText storage.json 全文
     * @return 明文 userInfo JSON：{userId, account:{...}}（字段见 IDE UserStorage.parseUserInfo）
     */
    public JSONObject extractCloudideAuth(String storageJsonText) {
        if (storageJsonText == null || storageJsonText.trim().isEmpty()) {
            throw new IllegalStateException("storage.json 内容为空");
        }
        JSONObject root;
        try {
            root = JSON.parseObject(storageJsonText);
        } catch (Exception e) {
            throw new IllegalStateException("不是合法的 JSON（请粘贴 storage.json 全文）");
        }
        String payload = root.getString("iCubeAuthInfo://icube.cloudide");
        if (payload == null || payload.trim().isEmpty()) {
            // 兼容 IDE 未登录/迁移形态：icube-dc:<deviceId> 键也可含同结构凭据
            for (String k : root.keySet()) {
                if (k.startsWith("iCubeAuthInfo://icube-dc:")) {
                    payload = root.getString(k);
                    break;
                }
            }
        }
        if (payload == null || payload.trim().isEmpty()) {
            throw new IllegalStateException("storage.json 中没有 iCubeAuthInfo 凭据（IDE 可能未登录）");
        }
        String plain;
        try {
            plain = decrypt(payload);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("密文 base64 解码失败——请确认粘贴的是完整一行");
        } catch (Exception e) {
            throw new IllegalStateException("解密失败：" + e.getMessage());
        }
        if (plain == null) {
            throw new IllegalStateException("解密校验不过——密文不完整或被改动过");
        }
        JSONObject userInfo;
        try {
            userInfo = JSON.parseObject(plain);
        } catch (Exception e) {
            throw new IllegalStateException("解密结果不是 JSON（版本可能不兼容）");
        }
        return userInfo;
    }

    /**
     * 从解密出的明文提取可落槽的 token 形态。
     * 实测明文结构（2026-12-25）：{token(JWT), refreshToken, expiredAt, refreshExpiredAt,
     * tokenReleaseAt, userId, uidFusionInfo, host, userRegion, account{...}}——顶层扁平，
     * access token 字段名是 token 而非 accessToken。
     */
    public JSONObject extractTokens(JSONObject userInfo) {
        JSONObject out = new JSONObject();
        out.put("userId", userInfo.getString("userId") == null ? "" : userInfo.getString("userId"));
        String rt = firstNonBlank(userInfo, "refreshToken", "refresh_token");
        String at = firstNonBlank(userInfo, "token", "accessToken", "access_token");
        // 兼容未来可能的 account 包裹层
        JSONObject account = userInfo.getJSONObject("account");
        if (account != null) {
            if (rt.isEmpty()) rt = firstNonBlank(account, "refreshToken", "refresh_token");
            if (at.isEmpty()) at = firstNonBlank(account, "token", "accessToken", "access_token");
        }
        out.put("refreshToken", rt);
        out.put("accessToken", at);
        if (rt.isEmpty() && at.isEmpty()) {
            // key 名不含秘密，可辅助定位字段名差异
            throw new IllegalStateException("解密成功但没有 token 字段（顶层 key：" + String.join(",", userInfo.keySet()) + "），请反馈开发者");
        }
        return out;
    }

    private static String firstNonBlank(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.getString(k);
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }
}
