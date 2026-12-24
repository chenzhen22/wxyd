package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * TraeCredentialStore 双槽位文件单测：个人槽 credential-personal.json 与企业槽
 * credential.json 互不干扰；save 的 merge 语义（不覆盖已存在的 machineId/deviceId）。
 */
public class TraeCredentialStoreTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private String originalUserDir;

    @Before
    public void setUp() throws IOException {
        originalUserDir = System.getProperty("user.dir");
        File dir = tmp.newFolder("trae-test");
        System.setProperty("user.dir", dir.getAbsolutePath());
    }

    @After
    public void tearDown() {
        System.setProperty("user.dir", originalUserDir);
    }

    @Test
    public void storePathSlotFilenames() {
        assertEquals("credential-personal.json",
                TraeCredentialStore.storePath(TraeCredentialStore.PERSONAL_FILE).getFileName().toString());
        assertEquals("credential.json",
                TraeCredentialStore.storePath().getFileName().toString());
        // 无参版本必须仍指向企业槽文件
        assertEquals(TraeCredentialStore.storePath("credential.json"), TraeCredentialStore.storePath());
    }

    @Test
    public void savePersonalSlotGeneratesFingerprintOnce() {
        JSONObject payload = new JSONObject();
        TraeCredentialStore.save(TraeCredentialStore.PERSONAL_FILE, payload);

        JSONObject loaded = TraeCredentialStore.load(TraeCredentialStore.PERSONAL_FILE);
        assertNotNull(loaded);
        // 未粘贴凭据时 access_token 归一化为空串（fromPayload text() 语义）
        assertEquals("", TraeCredentialStore.fromPayload(loaded).accessToken);
        assertTrue(loaded.getString("machineId").matches("[0-9a-f]{64}"));
        assertTrue(loaded.getString("deviceId").matches("[1-9]\\d{14}"));

        // 企业槽文件不应被波及
        assertTrue(!TraeCredentialStore.storePath().toFile().exists());
    }

    @Test
    public void saveDoesNotOverwriteExistingFingerprint() {
        JSONObject first = new JSONObject();
        TraeCredentialStore.save(TraeCredentialStore.PERSONAL_FILE, first);
        JSONObject loaded1 = TraeCredentialStore.load(TraeCredentialStore.PERSONAL_FILE);
        String machineId = loaded1.getString("machineId");
        String deviceId = loaded1.getString("deviceId");

        JSONObject second = new JSONObject();
        second.put("access_token", "test-access-token-value");
        // 正常调用方（toPayload）会把已有指纹带上；save 不得重新生成/覆盖
        second.put("machineId", machineId);
        second.put("deviceId", deviceId);
        TraeCredentialStore.save(TraeCredentialStore.PERSONAL_FILE, second);

        JSONObject loaded2 = TraeCredentialStore.load(TraeCredentialStore.PERSONAL_FILE);
        assertEquals(machineId, loaded2.getString("machineId"));
        assertEquals(deviceId, loaded2.getString("deviceId"));
    }
}
