package com.cyz.wbgateway.trae;

import com.cyz.wbgateway.WbUpstreamException;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * TraeProvider 双槽路由纯逻辑测试：shouldFailover 判定真值表（不碰网络）。
 */
public class TraeProviderSlotTest {

    @Test
    public void hardCredit_failsOver() {
        assertTrue(TraeProvider.shouldFailover(
                new WbUpstreamException(WbUpstreamException.KIND_HARD_CREDIT, 402, "积分用尽")));
    }

    @Test
    public void softRate_failsOver() {
        assertTrue(TraeProvider.shouldFailover(
                new WbUpstreamException(WbUpstreamException.KIND_SOFT_RATE, 429, "限流")));
    }

    @Test
    public void sessionDead_failsOver() {
        assertTrue(TraeProvider.shouldFailover(
                new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 401, "登录态失效")));
    }

    @Test
    public void notFound_failsOver() {
        assertTrue(TraeProvider.shouldFailover(
                new WbUpstreamException(WbUpstreamException.KIND_NOT_FOUND, 502, "模型不存在")));
    }

    @Test
    public void noCredentialMessage_failsOver() {
        assertTrue(TraeProvider.shouldFailover(
                new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 401,
                        "登录态失效，请先在管理页粘贴凭据")));
        assertTrue(TraeProvider.shouldFailover(
                new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 401,
                        "个人版未登录，请先在管理页粘贴凭据")));
    }

    @Test
    public void serverKind_doesNotFailOver() {
        assertFalse(TraeProvider.shouldFailover(
                new WbUpstreamException(WbUpstreamException.KIND_SERVER, 502, "上游 500")));
    }

    @Test
    public void clientKind_doesNotFailOver() {
        assertFalse(TraeProvider.shouldFailover(
                new WbUpstreamException(WbUpstreamException.KIND_CLIENT, 400, "参数错误")));
    }

    @Test
    public void nullMessage_doesNotFailOver() {
        assertFalse(TraeProvider.shouldFailover(
                new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0, null)));
    }
}
