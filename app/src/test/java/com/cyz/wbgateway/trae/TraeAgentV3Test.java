package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** TraeAgentV3 封包/解包/flatten/tools 自测（无网络；封包算法对照 Node 参考实现验证） */
public class TraeAgentV3Test {

    @Test
    public void sealUnsealRoundtrip() {
        String plain = "{\"hello\":\"world\",\"n\":123}";
        byte[] salt = new byte[8];
        byte[] nonce = new byte[12];
        new java.security.SecureRandom().nextBytes(salt);
        new java.security.SecureRandom().nextBytes(nonce);
        long at = 1798190871L;
        TraeAgentV3.Sealed s = TraeAgentV3.seal(plain, salt, nonce, at);
        // body = base64(nonce[12] || ct || tag[16]) → 明文长度 + 28
        byte[] raw = java.util.Base64.getDecoder().decode(s.body);
        assertEquals(plain.getBytes(StandardCharsets.UTF_8).length + 28, raw.length);
        assertEquals(String.valueOf(at), s.at);
        assertEquals(16, s.pin.length());
        String back = TraeAgentV3.unseal(s.body, s.pin, s.at);
        assertEquals(plain, back);
    }

    @Test
    public void sealDifferentSaltsDiffer() {
        String plain = "x";
        TraeAgentV3.Sealed a = TraeAgentV3.seal(plain, new byte[]{1,2,3,4,5,6,7,8},
                new byte[12], 1000L);
        TraeAgentV3.Sealed b = TraeAgentV3.seal(plain, new byte[]{9,10,11,12,13,14,15,16},
                new byte[12], 1000L);
        assertFalse(a.body.equals(b.body));
        assertFalse(a.pin.equals(b.pin));
    }

    @Test
    public void flattenMapsRoles() {
        JSONArray msgs = new JSONArray();
        msgs.add(new JSONObject().fluentPut("role", "system").fluentPut("content", "You are helpful"));
        msgs.add(new JSONObject().fluentPut("role", "user").fluentPut("content", "hi"));
        JSONObject flat = TraeAgentV3.flatten(msgs);
        assertNotNull(flat);
        assertEquals("User: hi", flat.getString("prompt"));
        assertEquals("You are helpful", flat.getString("system"));
    }

    @Test
    public void flattenAssistantToolCallsAndToolResults() {
        JSONArray msgs = new JSONArray();
        msgs.add(new JSONObject().fluentPut("role", "user").fluentPut("content", "list files"));
        JSONObject fn = new JSONObject();
        fn.put("name", "ls");
        fn.put("arguments", "{}");
        JSONObject tc = new JSONObject();
        tc.put("id", "c1");
        tc.put("type", "function");
        tc.put("function", fn);
        msgs.add(new JSONObject().fluentPut("role", "assistant").fluentPut("content", "")
                .fluentPut("tool_calls", new JSONArray(Collections.singletonList(tc))));
        msgs.add(new JSONObject().fluentPut("role", "tool").fluentPut("tool_call_id", "c1")
                .fluentPut("name", "ls").fluentPut("content", "a.txt\nb.txt"));
        JSONObject flat = TraeAgentV3.flatten(msgs);
        assertNotNull(flat);
        String p = flat.getString("prompt");
        assertTrue(p.contains("User: list files"));
        assertTrue(p.contains("[Assistant called tool ls (call_id=c1)"));
        assertTrue(p.contains("Tool result (call_id=c1, name=ls):"));
        assertTrue(p.contains("a.txt"));
    }

    @Test
    public void flattenRejectsImageInLastUserTurn() {
        JSONArray msgs = new JSONArray();
        JSONObject img = new JSONObject();
        img.put("type", "image_url");
        img.put("image_url", new JSONObject().fluentPut("url", "http://x/1.png"));
        msgs.add(new JSONObject().fluentPut("role", "user")
                .fluentPut("content", new JSONArray(Arrays.asList(img))));
        assertNull("最后一轮 user 带图片应返回 null（task 承载不了）", TraeAgentV3.flatten(msgs));
    }

    @Test
    public void flattenHistoryImageIsAnnotated() {
        JSONArray msgs = new JSONArray();
        JSONObject img = new JSONObject();
        img.put("type", "image_url");
        img.put("image_url", new JSONObject().fluentPut("url", "http://x/1.png"));
        msgs.add(new JSONObject().fluentPut("role", "user")
                .fluentPut("content", new JSONArray(Arrays.asList(img))));
        msgs.add(new JSONObject().fluentPut("role", "assistant").fluentPut("content", "done"));
        msgs.add(new JSONObject().fluentPut("role", "user").fluentPut("content", "thanks"));
        JSONObject flat = TraeAgentV3.flatten(msgs);
        assertNotNull(flat);
        assertTrue(flat.getString("prompt").contains("历史图片"));
        assertFalse(flat.getString("prompt").contains("image_url"));
    }

    @Test
    public void toolsOfProducesMapNames() {
        JSONArray tools = new JSONArray();
        JSONObject fn = new JSONObject();
        fn.put("name", "ls");
        fn.put("description", "list");
        fn.put("parameters", new JSONObject().fluentPut("type", "object"));
        tools.add(new JSONObject().fluentPut("type", "function").fluentPut("function", fn));
        JSONObject w = TraeAgentV3.toolsOf(tools, null);
        // mcp_tool_name 必须是 map（{client:[...]}），列表是 400
        assertTrue(w.getJSONObject("names") instanceof JSONObject);
        JSONArray clientNames = w.getJSONObject("names").getJSONArray("client");
        assertEquals("ls", clientNames.getString(0));
        assertEquals("client_ls", w.getJSONArray("list").getJSONObject(0)
                .getJSONArray("tools").getJSONObject(0).getString("full_label"));
    }

    @Test
    public void stripMaxSuffixOnlyForUnknown() {
        HashSet<String> known = new HashSet<>(Collections.singletonList("qwen4-max"));
        assertEquals("qwen4-max", TraeAgentV3.stripMaxSuffix("qwen4-max", known));
        assertEquals("qwen4", TraeAgentV3.stripMaxSuffix("qwen4-max", new HashSet<>()));
        assertEquals("glm-5.3-flash", TraeAgentV3.stripMaxSuffix("glm-5.3-flash", null));
    }

    @Test
    public void deviceKeepsModernShapes() {
        TraeCredentialStore.Credential c = new TraeCredentialStore.Credential();
        c.uid = "123";
        c.deviceId = "100000000000001";   // 15 位
        c.machineId = repeat64("a");     // 64 hex
        String[] d = TraeAgentV3.device(c);
        assertEquals("100000000000001", d[0]);
        assertEquals(repeat64("a"), d[1]);
    }

    @Test
    public void buildTaskCoreFields() {
        TraeCredentialStore.Credential c = new TraeCredentialStore.Credential();
        c.accessToken = "JWT";
        c.uid = "42";
        c.deviceId = "100000000000001";
        c.machineId = repeat64("b");
        JSONArray msgs = new JSONArray();
        msgs.add(new JSONObject().fluentPut("role", "user").fluentPut("content", "hi"));
        JSONObject task = TraeAgentV3.buildTask(c, "glm-5.3-flash", msgs, null, null);
        assertNotNull(task);
        assertEquals("solo_agent", task.getString("agent_type"));
        assertEquals("glm-5.3-flash", task.getString("model_name"));
        assertEquals("glm-5.3-flash", task.getString("config_name"));
        assertEquals("v3", task.getString("agent_version"));
        assertEquals("42", task.getString("user_id"));
        assertEquals("JWT", task.getJSONObject("extra").getString("auth_token"));
        // mcp_tool_name 是 map（空 tools 时空对象）
        assertTrue(task.getJSONObject("mcp_tool_name") instanceof JSONObject);
        // raw_rules 无 system 时为空数组
        assertEquals(0, task.getJSONArray("raw_rules").size());
        // unseal 后 body 可还原出 task JSON（封包语义端到端）
        TraeAgentV3.Sealed s = TraeAgentV3.seal(task.toJSONString());
        assertEquals(task.toJSONString(), TraeAgentV3.unseal(s.body, s.pin, s.at));
    }

    @Test
    public void buildTaskRejectsImageRequest() {
        TraeCredentialStore.Credential c = new TraeCredentialStore.Credential();
        c.accessToken = "JWT";
        c.uid = "42";
        JSONArray msgs = new JSONArray();
        JSONObject img = new JSONObject();
        img.put("type", "image_url");
        img.put("image_url", new JSONObject().fluentPut("url", "http://x/1.png"));
        msgs.add(new JSONObject().fluentPut("role", "user")
                .fluentPut("content", new JSONArray(Collections.singletonList(img))));
        assertNull(TraeAgentV3.buildTask(c, "glm-5.3-flash", msgs, null, null));
    }

    @Test
    public void unwrapCallStripsClientPrefix() {
        JSONObject args = new JSONObject();
        args.put("tool_name", "client_ls");
        args.put("args", new JSONObject().fluentPut("path", "/tmp"));
        JSONObject out = TraeAgentV3Stream.unwrapCall("run_mcp", args,
                new HashSet<>(Collections.singletonList("ls")));
        assertEquals("ls", out.getString("name"));
        assertEquals("/tmp", out.getJSONObject("args").getString("path"));
        // 非 run_mcp 原样
        JSONObject plain = TraeAgentV3Stream.unwrapCall("ls", new JSONObject(), new HashSet<>());
        assertEquals("ls", plain.getString("name"));
    }

    @Test
    public void mergeArgsConcatenatesFragments() {
        java.util.List<Object> pieces = Arrays.asList(
                (Object) "{\"a\":\"hel\"}",
                "{\"a\":\"lo world\",\"b\":1}");
        JSONObject merged = TraeAgentV3Stream.mergeArgs(pieces);
        assertEquals("hello world", merged.getString("a"));
        assertEquals(1, merged.getIntValue("b"));
    }

    /** Java 8 无 String.repeat */
    private static String repeat64(String s) {
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < 64; i++) sb.append(s);
        return sb.toString();
    }
}
