package com.cyz.wbgateway.trae;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * TraeClient 双槽位纯逻辑测试（不碰网络）：isPersonalDeadError 判定与 Slot 枚举。
 * 依赖：单测目录 user.dir 下无 data/trae 凭据文件即可，不做任何 IO。
 */
public class TraeClientSlotTest {

    /* ==================== isPersonalDeadError ==================== */

    @Test
    public void code30021_isPersonalDead() {
        assertTrue(TraeClient.isPersonalDeadError("", 30021));
        assertTrue(TraeClient.isPersonalDeadError(null, 30021));
        assertTrue(TraeClient.isPersonalDeadError("随便什么文案", 30021));
    }

    @Test
    public void expiryMessage_isPersonalDead() {
        assertTrue(TraeClient.isPersonalDeadError("refresh_token 已失效，请重新粘贴", 0));
        assertTrue(TraeClient.isPersonalDeadError("token 失效", -1));
        // 非 30021 code 但文案含失效 → 仍判死
        assertTrue(TraeClient.isPersonalDeadError("已失效", 1001));
    }

    @Test
    public void networkTimeout_isNotPersonalDead() {
        assertFalse(TraeClient.isPersonalDeadError("timeout", 0));
        assertFalse(TraeClient.isPersonalDeadError("HTTP 502：Bad Gateway", 0));
        assertFalse(TraeClient.isPersonalDeadError("Connect timed out", -1));
    }

    @Test
    public void otherCode_isNotPersonalDead() {
        assertFalse(TraeClient.isPersonalDeadError("换取失败", 90001));
        assertFalse(TraeClient.isPersonalDeadError(null, 0));
        assertFalse(TraeClient.isPersonalDeadError("", 0));
    }

    /* ==================== Slot 枚举与无参委托 ==================== */

    @Test
    public void slotEnumValues() {
        TraeClient.Slot[] slots = TraeClient.Slot.values();
        assertEquals(2, slots.length);
        assertSame(TraeClient.Slot.ENTERPRISE, slots[0]);
        assertSame(TraeClient.Slot.PERSONAL, slots[1]);
        assertEquals("ENTERPRISE", TraeClient.Slot.ENTERPRISE.name());
        assertEquals("PERSONAL", TraeClient.Slot.PERSONAL.name());
    }
}
