package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * TraePersonalLoginService 单测：buildLoginUrl 参数全表、parseTraeCallback 回调解析
 * （refreshToken 直取 / userJwt.RefreshToken 兜底 / userInfo / PKCE 拒绝 / 全空拒绝）、
 * startLogin 指纹先落盘 + state 注册、consumeCallback state 生命周期。
 */
public class TraePersonalLoginServiceTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private String originalUserDir;
    private TraePersonalLoginService service;

    @Before
    public void setUp() throws Exception {
        originalUserDir = System.getProperty("user.dir");
        File dir = tmp.newFolder("trae-personal-test");
        System.setProperty("user.dir", dir.getAbsolutePath());
        service = new TraePersonalLoginService();
        setField(service, "callbackBaseUrl", "https://wxyd.example.com/api");
    }

    @After
    public void tearDown() {
        System.setProperty("user.dir", originalUserDir);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static String decodedParam(String url, String key) throws Exception {
        String query = url.substring(url.indexOf('?') + 1);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
            }
        }
        return "";
    }

    /* ==================== buildLoginUrl ==================== */

    @Test
    public void buildLoginUrlFullParamTable() throws Exception {
        String machineId = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String deviceId = "123456789012345";
        String callbackUrl = "https://wxyd.example.com/api/gateway/admin/trae/personal/callback?state=abc123";
        String url = TraePersonalLoginService.buildLoginUrl(machineId, deviceId, callbackUrl);

        assertTrue(url.startsWith("https://www.trae.cn/authorization?"));
        assertTrue(url.contains("client_id=" + TraeClient.CLIENT_ID));
        assertTrue(url.contains("login_channel=native_ide"));
        assertTrue(url.contains("auth_type=local"));
        assertTrue(url.contains("auth_from=solo"));
        assertTrue(url.contains("login_version=1"));
        assertTrue(url.contains("redirect=0"));
        assertTrue(url.contains("machine_id=" + machineId));
        assertTrue(url.contains("device_id=" + deviceId));
        assertTrue(url.contains("x_device_id=" + deviceId));
        assertTrue(url.contains("x_machine_id=" + machineId));
        assertTrue(url.contains("x_device_brand=PC"));
        assertTrue(url.contains("x_device_type=PC"));
        assertTrue(url.contains("x_os_version=1.0"));
        assertTrue(url.contains("x_app_type=stable"));
        // login_trace_id = machineId+deviceId 取末 16 位
        String trace = machineId + deviceId;
        String expectedTrace = trace.substring(trace.length() - 16);
        assertEquals(expectedTrace, decodedParam(url, "login_trace_id"));
        // auth_callback_url 编码正确，解码后含 state
        assertEquals(callbackUrl, decodedParam(url, "auth_callback_url"));
        // plugin_version / x_app_version 固定值
        assertEquals("2.3.62834", decodedParam(url, "plugin_version"));
        assertEquals(TraeClient.IDE_VERSION, decodedParam(url, "x_app_version"));
    }

    @Test
    public void buildLoginUrlTraceIdPadsShortIds() throws Exception {
        // machineId+deviceId 不足 16 位时左补 0
        String url = TraePersonalLoginService.buildLoginUrl("abc", "12", "https://cb");
        assertEquals("00000000000abc12", decodedParam(url, "login_trace_id"));
    }

    /* ==================== parseTraeCallback ==================== */

    @Test
    public void parseRefreshTokenDirect() {
        JSONObject p = TraePersonalLoginService.parseTraeCallback(
                "https://cb?refreshToken=rt-123&userInfo=" + enc("{\"UserID\":\"u1\",\"ScreenName\":\"张三\",\"TenantID\":\"t1\"}"));
        assertNotNull(p);
        assertEquals("rt-123", p.getString("refreshToken"));
        assertEquals("u1", p.getString("uid"));
        assertEquals("张三", p.getString("nickname"));
        assertEquals("t1", p.getString("enterpriseId"));
    }

    @Test
    public void parseUserJwtRefreshFallbackAndTokenAsAccess() {
        String jwt = enc("{\"Token\":\"tk-1\",\"RefreshToken\":\"rt-2\"}");
        JSONObject p = TraePersonalLoginService.parseTraeCallback(
                "https://cb?userJwt=" + jwt + "&userInfo=" + enc("{\"UserID\":\"u9\"}"));
        assertNotNull(p);
        assertEquals("rt-2", p.getString("refreshToken"));
        assertEquals("", p.getString("accessToken"));
        assertEquals("u9", p.getString("uid"));
    }

    @Test
    public void parseUserJwtTokenOnlyUsesTokenAsAccess() {
        String jwt = enc("{\"Token\":\"tk-only\"}");
        JSONObject p = TraePersonalLoginService.parseTraeCallback("https://cb?userJwt=" + jwt);
        assertNotNull(p);
        assertEquals("", p.getString("refreshToken"));
        assertEquals("tk-only", p.getString("accessToken"));
    }

    @Test
    public void parseNoTokenNoRtThrows() {
        try {
            TraePersonalLoginService.parseTraeCallback("https://cb?userInfo=" + enc("{\"UserID\":\"u\"}"));
            fail("应抛出异常");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("refreshToken"));
        }
    }

    @Test
    public void parsePkceAuthCodeThrows() {
        try {
            TraePersonalLoginService.parseTraeCallback("https://cb?code=pk-code&state=s1");
            fail("应抛出异常");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("PKCE"));
        }
        try {
            TraePersonalLoginService.parseTraeCallback("https://cb?authCodeInfo=" + enc("{\"code\":\"c1\"}"));
            fail("应抛出异常");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("PKCE"));
        }
    }

    @Test
    public void parseCallbackCarryingStatePreserved() {
        // 我们的回调 URL 自带 state（startLogin 塞进去的），解析时原样透传
        JSONObject p = TraePersonalLoginService.parseTraeCallback(
                "https://cb?state=st-9&refreshToken=rt-x");
        assertEquals("st-9", p.getString("state"));
    }

    /* ==================== startLogin / consumeCallback ==================== */

    @Test
    public void startLoginRequiresCallbackBaseUrl() throws Exception {
        TraePersonalLoginService noCfg = new TraePersonalLoginService();
        try {
            noCfg.startLogin();
            fail("应抛出异常");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("未配置回调地址"));
        }
    }

    @Test
    public void startLoginSavesFingerprintAndRegistersState() throws Exception {
        String url = service.startLogin();
        assertTrue(url.startsWith("https://www.trae.cn/authorization?"));

        // 指纹先落盘
        JSONObject personal = TraeCredentialStore.load(TraeCredentialStore.PERSONAL_FILE);
        assertNotNull(personal);
        assertTrue(personal.getString("machineId").matches("[0-9a-f]{64}"));
        assertTrue(personal.getString("deviceId").matches("[1-9]\\d{14}"));

        // login URL 的 auth_callback_url 带 state，且 state 已注册
        String callbackUrl = decodedParam(url, "auth_callback_url");
        String state = new java.net.URL(callbackUrl.split("\\?", 2)[0] + "?" + callbackUrl.split("\\?", 2)[1])
                .getQuery();
        String stateVal = null;
        for (String pair : callbackUrl.split("\\?", 2)[1].split("&")) {
            if (pair.startsWith("state=")) stateVal = URLDecoder.decode(pair.substring(6), "UTF-8");
        }
        assertNotNull(stateVal);

        @SuppressWarnings("unchecked")
        Map<String, Long> states = (Map<String, Long>) statesField(service);
        assertTrue(states.containsKey(stateVal));

        // 再次 startLogin 复用同一指纹
        service.startLogin();
        JSONObject again = TraeCredentialStore.load(TraeCredentialStore.PERSONAL_FILE);
        assertEquals(personal.getString("machineId"), again.getString("machineId"));
        assertEquals(personal.getString("deviceId"), again.getString("deviceId"));
    }

    @Test
    public void consumeCallbackRejectsUnknownState() throws Exception {
        String url = "https://wxyd.example.com/api/gateway/admin/trae/personal/callback?refreshToken=rt&state=nope";
        try {
            service.consumeCallback(url);
            fail("应抛出异常");
        } catch (IllegalStateException e) {
            assertTrue(!e.getMessage().contains("nope")); // 消息不回显 query 内容
            assertTrue(!e.getMessage().contains("refreshToken"));
        }
    }

    @Test
    public void consumeCallbackRejectsMissingState() {
        String url = "https://cb?refreshToken=rt";
        try {
            service.consumeCallback(url);
            fail("应抛出异常");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("state"));
        }
    }

    @Test
    public void consumeCallbackValidatesThenDelegatesToParse() throws Exception {
        // 注册 state 后用带 userJwt.Token 的回调走通 state 校验；
        // ingestPersonalParsed 由真实 TraeClient 走网络，此处仅注入 stub 验证委托（单一解析：回调路径
        // 经 parseTraeCallback 解析后把 RT/Token 直接交给 TraeClient，不再走 exchangePersonalInput 粘贴降级）。
        service.startLogin();
        @SuppressWarnings("unchecked")
        Map<String, Long> states = (Map<String, Long>) statesField(service);
        String state = states.keySet().iterator().next();
        String jwt = enc("{\"Token\":\"tk\"}");

        TraeClient stub = new TraeClient() {
            @Override
            public synchronized TraeCredentialStore.Credential ingestPersonalParsed(
                    String refreshToken, String accessToken, String uid, String nickname) {
                // 委托收到的应是解析出的 Token（userJwt.Token），而非原始 URL
                throw new RuntimeException("DELEGATED:token=" + accessToken);
            }
        };
        setField(service, "traeClient", stub);

        String url = "https://wxyd.example.com/api/gateway/admin/trae/personal/callback?state=" + state + "&userJwt=" + jwt;
        try {
            service.consumeCallback(url);
            fail("应委托给 TraeClient 并被 stub 拦截");
        } catch (RuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("DELEGATED:token=tk"));
        }
        // state 已消费（single-use）
        assertTrue(!states.containsKey(state));
    }

    @Test
    public void consumeCallbackStateExpiredRejected() throws Exception {
        service.startLogin();
        @SuppressWarnings("unchecked")
        Map<String, Long> states = (Map<String, Long>) statesField(service);
        String state = states.keySet().iterator().next();
        states.put(state, System.currentTimeMillis() - 1000); // 置为已过期

        String url = "https://cb?state=" + state + "&refreshToken=rt";
        try {
            service.consumeCallback(url);
            fail("应抛出异常");
        } catch (IllegalStateException e) {
            assertTrue(!e.getMessage().contains("rt"));
        }
        assertTrue(!states.containsKey(state)); // 过期即清除
    }

    private static Object statesField(TraePersonalLoginService s) throws Exception {
        Field f = TraePersonalLoginService.class.getDeclaredField("pendingStates");
        f.setAccessible(true);
        return f.get(s);
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
