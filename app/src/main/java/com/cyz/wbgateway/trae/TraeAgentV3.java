package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * TRAE agent v3 通道（create_agent_task）——照 xdpool traeAgentV3（移植自
 * @magpie-community/opencode-trae-auth 0.2.85）的 Java 移植。
 * <p>
 * <b>为什么需要它（2026-12-25 实测）</b>：2026-12-21 起 TRAE 上游对
 * {@code llm_utils_chat} 大面积判 4011 {@code access_rejected [U002]}（企业槽与
 * 新注册个人槽账号均中招），而同一 token 走 {@code create_agent_task} 200 并正常
 * 回答（xdpool plugins#2204/#2409）。本类只做「组包 + 封包 + 头表」；HTTP 与 SSE
 * 消费在 {@link TraeAgentV3Stream}。
 * <p>
 * <b>封包</b>：body 用 AES-256-GCM——客户端 key（{@link #BASE_KEY}）前 8 字节与随机
 * 8 字节 salt 异或（hex 作 {@code X-Request-Pin}），12 字节 nonce，
 * {@code X-Requested-At}（Unix 秒）作 AAD，body = base64(nonce || ciphertext || tag)。
 * <p>
 * <b>约束</b>：对话压成一段 user_input（{@link #flatten}）；工具的 mcp_tool_name
 * 必须是 map（{client:[name...]}，列表是 400）；config_name/model_name 用基础模型，
 * 绝不带 -max（4001）。15 位 device_id / 64 hex machine_id 原样使用。
 * <p>
 * 安全约定：auth_token 进 task.extra（封包后传输），本类日志不含 token/明文 body。
 */
public final class TraeAgentV3 {

    /** agent v3 端点（与 llm_utils_chat 不同 host！） */
    public static final String HOST = "https://api5-normal.mchost.guru";
    public static final String PATH = "/api/agent/v3/create_agent_task";
    /** 0.2.85 Trae CN 客户端自己的 key（trae2api-hub 同源）；只用于封本次请求的 body */
    public static final String BASE_KEY = "6195f24ca4d430f8a4833de7db8dac37d148a084e7464a351ffa68585c16b955";
    /** 0.2.85 客户端版本族（headers 与 task.ide_version 同源） */
    public static final String CLIENT_VERSION = "3.4.38";
    public static final String CLIENT_VERSION_CODE = "20261124";
    /** 站点 brand（X-Device-Brand 只作客户端指纹提示，不参与鉴权） */
    public static final String BRAND = "ASUS TUF Gaming A15 FA507RM_FA507RM";
    static final String MAX_SUFFIX = "-max";
    private static final int TAG_BITS = 128;

    private TraeAgentV3() {
    }

    /* ==================== 封包（seal） ==================== */

    /** 封包结果：body=base64(nonce||ct||tag)，pin=salt hex，at=Unix 秒（AAD 原文） */
    public static final class Sealed {
        public final String body;
        public final String pin;
        public final String at;

        Sealed(String body, String pin, String at) {
            this.body = body;
            this.pin = pin;
            this.at = at;
        }
    }

    /** AES-256-GCM 封包；密钥 = BASE_KEY 前 8 字节 XOR salt，AAD = at 的 ASCII */
    public static Sealed seal(String plain, byte[] salt, byte[] nonce, long atSeconds) {
        try {
            byte[] key = hexToBytes(BASE_KEY);
            for (int i = 0; i < 8; i++) key[i] ^= salt[i];
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(String.valueOf(atSeconds).getBytes(StandardCharsets.US_ASCII));
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[nonce.length + ct.length];
            System.arraycopy(nonce, 0, out, 0, nonce.length);
            System.arraycopy(ct, 0, out, nonce.length, ct.length);
            return new Sealed(Base64.getEncoder().encodeToString(out),
                    bytesToHex(salt), String.valueOf(atSeconds));
        } catch (Exception e) {
            throw new IllegalStateException("agent v3 封包失败：" + e.getMessage(), e);
        }
    }

    /** 随机 seal（测试可注入 salt/nonce/at） */
    public static Sealed seal(String plain) {
        SecureRandom r = new SecureRandom();
        byte[] salt = new byte[8];
        byte[] nonce = new byte[12];
        r.nextBytes(salt);
        r.nextBytes(nonce);
        return seal(plain, salt, nonce, System.currentTimeMillis() / 1000L);
    }

    /** unseal（测试与排查用）：seal 的逆运算，不起请求 */
    public static String unseal(String body, String pin, String at) {
        try {
            byte[] key = hexToBytes(BASE_KEY);
            byte[] salt = hexToBytes(pin);
            for (int i = 0; i < 8; i++) key[i] ^= salt[i];
            byte[] bytes = Base64.getDecoder().decode(body);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(TAG_BITS, java.util.Arrays.copyOfRange(bytes, 0, 12)));
            cipher.updateAAD(at.getBytes(StandardCharsets.US_ASCII));
            return new String(cipher.doFinal(bytes, 12, bytes.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("agent v3 unseal 失败：" + e.getMessage(), e);
        }
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /* ==================== 设备形状（0.2.85 chatDevice） ==================== */

    /** 已是 15 位 device_id / 64 hex machine_id 原样用；旧形状只派生临时值（绝不回写磁盘） */
    static String[] device(TraeCredentialStore.Credential c) {
        String uid = c.uid == null ? "" : c.uid;
        String deviceId = c.deviceId == null ? "" : c.deviceId;
        if (!deviceId.matches("\\d{15}")) {
            if (deviceId.isEmpty() && uid.isEmpty()) {
                deviceId = "";
            } else {
                String hex = sha256Hex("trae-cn-device\0" + deviceId + "\0" + uid).substring(0, 30);
                deviceId = String.valueOf(new java.math.BigInteger(hex, 16)
                        .mod(new java.math.BigInteger("900000000000000"))
                        .add(new java.math.BigInteger("100000000000000")));
            }
        }
        String machine = c.machineId == null ? "" : c.machineId;
        String machineId = machine.matches("[0-9a-fA-F]{64}")
                ? machine
                : sha256Hex("trae-cn-machine\0" + machine + "\0" + uid);
        return new String[]{deviceId, machineId};
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest h = MessageDigest.getInstance("SHA-256");
            byte[] d = h.digest(s.getBytes(StandardCharsets.UTF_8));
            return bytesToHex(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /* ==================== 消息压缩（flatten） ==================== */

    /**
     * OpenAI messages → {prompt, system}；对话压成一段 prompt（harness 版 flatten）。
     * 最后一轮用户消息带图片时返回 null（agent task 只收已上传的图片）。
     */
    static JSONObject flatten(JSONArray messages) {
        if (messages == null) return null;
        // 记录 tool-call id → name（tool 结果标注用）
        Map<String, String> names = new LinkedHashMap<>();
        for (int i = 0; i < messages.size(); i++) {
            JSONObject msg = messages.getJSONObject(i);
            if (msg == null) continue;
            JSONArray content = asArray(msg.get("content"));
            for (int j = 0; j < content.size(); j++) {
                JSONObject block = content.getJSONObject(j);
                if (block != null && "tool_calls".equals(block.getString("type"))
                        && block.getString("id") != null && block.getString("name") != null) {
                    names.put(block.getString("id"), block.getString("name"));
                }
            }
        }
        // 最后一轮连续 user 消息之后的部分若含图片 → 承载不了
        int turn = messages.size();
        while (turn > 0 && "user".equals(roleOf(messages.getJSONObject(turn - 1)))) turn--;
        for (int i = turn; i < messages.size(); i++) {
            if (hasImage(messages.getJSONObject(i))) return null;
        }
        List<String> blocks = new ArrayList<>();
        List<String> system = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            JSONObject msg = messages.getJSONObject(i);
            if (msg == null) continue;
            String role = roleOf(msg).toLowerCase();
            JSONArray content = asArray(msg.get("content"));
            if ("system".equals(role) || "developer".equals(role)) {
                String said = textOf(content);
                if (!said.isEmpty()) system.add(said);
                continue;
            }
            if ("user".equals(role)) {
                // OpenAI 形态：tool 结果是 role=tool 的独立消息（下面分支），user 里只有文本/图片
                // （最后一轮 user 带图已在 turn 扫描整体拒绝；此处历史图片由 textOf 替换占位文案）
                String said = textOf(content);
                if (!said.isEmpty()) blocks.add("User: " + said);
                continue;
            }
            if ("assistant".equals(role)) {
                String said = textOf(content);
                StringBuilder out = new StringBuilder(said.isEmpty() ? "Assistant:" : "Assistant: " + said);
                // assistant tool_calls（OpenAI 形态）→ 内联标注
                JSONArray tcs = msg.getJSONArray("tool_calls");
                if (tcs != null) {
                    for (int j = 0; j < tcs.size(); j++) {
                        JSONObject tc = tcs.getJSONObject(j);
                        if (tc == null) continue;
                        JSONObject fn = tc.getJSONObject("function");
                        String name = fn == null ? tc.getString("name") : fn.getString("name");
                        String args = fn == null ? "" : String.valueOf(
                                fn.get("arguments") instanceof String
                                        ? fn.getString("arguments") : String.valueOf(fn == null ? "" : fn.get("arguments")));
                        out.append("\n[Assistant called tool ").append(name == null ? "" : name)
                                .append(" (call_id=").append(tc.getString("id") == null ? "" : tc.getString("id"))
                                .append(") with arguments: ").append(args).append("]");
                    }
                }
                blocks.add(out.toString());
                continue;
            }
            if ("tool".equals(role) || "function".equals(role)) {
                String id = msg.getString("tool_call_id") == null ? "" : msg.getString("tool_call_id");
                String name = msg.getString("name") == null ? names.getOrDefault(id, "") : msg.getString("name");
                blocks.add("Tool result (call_id=" + id + (name.isEmpty() ? "" : ", name=" + name) + "):\n" + textOf(content));
                continue;
            }
            String said = textOf(content);
            blocks.add(role + ": " + said);
        }
        if (blocks.isEmpty()) return null;
        JSONObject out = new JSONObject();
        out.put("prompt", String.join("\n\n", blocks));
        out.put("system", String.join("\n\n", system));
        return out;
    }

    /** role 读取（fastjson2 无 optString）：null/空归 "user" */
    private static String roleOf(JSONObject msg) {
        String r = msg == null ? null : msg.getString("role");
        return r == null || r.isEmpty() ? "user" : r;
    }

    /** content 字符串→[{type:text,text}]；其它原样成数组；null→空数组 */
    private static JSONArray asArray(Object content) {
        JSONArray arr = new JSONArray();
        if (content instanceof String) {
            JSONObject t = new JSONObject();
            t.put("type", "text");
            t.put("text", content);
            arr.add(t);
        } else if (content instanceof JSONArray) {
            arr.addAll((JSONArray) content);
        }
        return arr;
    }

    /** harness image block / OpenAI image_url 判定 */
    static boolean hasImage(JSONObject msg) {
        if (msg == null) return false;
        JSONArray content = asArray(msg.get("content"));
        for (int i = 0; i < content.size(); i++) {
            Object o = content.get(i);
            if (!(o instanceof JSONObject)) continue;
            JSONObject block = (JSONObject) o;
            String type = block.getString("type");
            if ("image".equals(type) || "image_url".equals(type) || "input_image".equals(type)
                    || block.get("image_url") != null) return true;
        }
        return false;
    }

    /** 文本块拼接（xdpool traeAgentV3TextOf） */
    static String textOf(JSONArray content) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < content.size(); i++) {
            Object o = content.get(i);
            if (o instanceof String) {
                sb.append((String) o);
                continue;
            }
            if (!(o instanceof JSONObject)) continue;
            JSONObject block = (JSONObject) o;
            String type = block.getString("type");
            if ("text".equals(type) || "input_text".equals(type) || "output_text".equals(type)) {
                sb.append(block.getString("text") == null ? "" : block.getString("text"));
            } else if ("image".equals(type) || "image_url".equals(type) || "input_image".equals(type)) {
                sb.append("[历史图片（早前轮次已发过，本轮未重新附上）]");
            } else if ("tool_calls".equals(type) || "tool-call".equals(type)) {
                JSONArray tcs = block.getJSONArray("content");
                if (tcs != null) sb.append(textOf(tcs));
            }
        }
        return sb.toString().trim();
    }

    /* ==================== 工具（mcp_tool_name 必须是 map） ==================== */

    /** OpenAI tools → agent v3 单 client MCP server 形态；返回 {list, names}（names 为 map） */
    static JSONObject toolsOf(JSONArray openAiTools, Object toolChoice) {
        JSONObject out = new JSONObject();
        JSONArray list = new JSONArray();
        JSONObject names = new JSONObject();
        JSONArray declared = new JSONArray();
        String only = "";
        if (toolChoice instanceof JSONObject) {
            JSONObject fn = ((JSONObject) toolChoice).getJSONObject("function");
            only = fn == null ? "" : fn.getString("name") == null ? "" : fn.getString("name");
        } else if (toolChoice instanceof String) {
            String s = ((String) toolChoice).trim();
            if (!"auto".equals(s) && !"required".equals(s) && !"any".equals(s) && !s.isEmpty()) only = s;
        }
        Set<String> seen = new LinkedHashSet<>();
        if (openAiTools != null) {
            for (int i = 0; i < openAiTools.size(); i++) {
                JSONObject t = openAiTools.getJSONObject(i);
                if (t == null) continue;
                JSONObject fn = t.getJSONObject("function");
                String name = (fn != null ? fn.getString("name") : t.getString("name"));
                name = name == null ? "" : name.trim();
                if (name.isEmpty() || seen.contains(name) || (!only.isEmpty() && !name.equals(only))) continue;
                seen.add(name);
                Object params = fn == null ? null : fn.get("parameters");
                String schema = params instanceof JSONObject ? ((JSONObject) params).toJSONString()
                        : params instanceof String ? (String) params : "{\"type\":\"object\",\"properties\":{}}";
                JSONObject tool = new JSONObject();
                tool.put("name", name);
                tool.put("full_label", "client_" + name);
                tool.put("description", fn == null ? "" : fn.getString("description") == null ? "" : fn.getString("description"));
                tool.put("input_schema", schema);
                list.add(tool);
                declared.add(name);
            }
        }
        if (!list.isEmpty()) {
            JSONObject server = new JSONObject();
            server.put("server_name", "client");
            server.put("defer_loading_server_name", "client");
            server.put("tools", list);
            JSONArray servers = new JSONArray();
            servers.add(server);
            names.put("client", new JSONArray(declared));
            out.put("list", servers);
            out.put("names", names);
            out.put("declared", declared);
        }
        return out;
    }

    /** -max 剥离：仅当模型不是目录独立条目时（known 集合由调用方传入） */
    static String stripMaxSuffix(String base, Set<String> known) {
        if (base == null || !base.endsWith(MAX_SUFFIX)) return base;
        return known != null && known.contains(base) ? base : base.substring(0, base.length() - MAX_SUFFIX.length());
    }

    /* ==================== task body（0.2.85 v3Body） ==================== */

    /**
     * 组装 create_agent_task body；null = 该请求 task 承载不了（最后一轮用户消息带图片）。
     *
     * @param credential 槽位凭据（AT/uid/device）
     * @param model      基础模型名（调用方已按目录剥离 -max）
     * @param messages   OpenAI messages
     * @param tools      OpenAI tools（可 null）
     * @param toolChoice OpenAI tool_choice（可 null）
     */
    public static JSONObject buildTask(TraeCredentialStore.Credential credential, String model,
                                       JSONArray messages, JSONArray tools, Object toolChoice) {
        JSONObject flat = flatten(messages);
        if (flat == null) return null;
        String prompt = flat.getString("prompt");
        String system = flat.getString("system");
        JSONObject toolWrap = toolsOf(tools, toolChoice);
        JSONArray toolList = toolWrap.getJSONArray("list") == null ? new JSONArray() : toolWrap.getJSONArray("list");
        JSONObject toolNames = toolWrap.getJSONObject("names") == null ? new JSONObject() : toolWrap.getJSONObject("names");
        String query = JSON.toJSONString(new Object[]{queryText(prompt)});
        String[] dev = device(credential);
        String sessionId = randomHex(24);
        JSONObject task = new JSONObject();
        task.put("agent_id", null);
        task.put("tunnel_id", null);
        task.put("is_custom_model", false);
        task.put("provider", "");
        task.put("conversation_id", uuid());
        task.put("session_id", sessionId);
        task.put("user_id", credential.uid == null ? "" : credential.uid);
        task.put("device_id", dev[0]);
        task.put("ide_version", CLIENT_VERSION);
        task.put("plugin_channel", "stable_cn");
        task.put("agent_type", "solo_agent");
        task.put("function", "solo_agent");
        task.put("config_name", model);
        task.put("model_name", model);
        task.put("config_source", 1);
        task.put("agent_version", "v3");
        task.put("mode_type", 2);
        task.put("is_solo_mode", true);
        task.put("session_type", "side_chat");
        task.put("permission_profile_id", "auto_approval");
        JSONObject extra = new JSONObject();
        extra.put("auth_token", credential.accessToken);
        extra.put("user_scope", "marscode");
        task.put("extra", extra);
        task.put("query", query);
        JSONObject userInput = new JSONObject();
        userInput.put("id", randomHex(24));
        JSONArray um = new JSONArray();
        JSONObject textMsg = new JSONObject();
        textMsg.put("type", "text");
        textMsg.put("text_content", prompt);
        um.add(textMsg);
        userInput.put("messages", um);
        userInput.put("query", query);
        task.put("user_input", userInput);
        task.put("history_id_list", new JSONArray());
        task.put("missing_history", null);
        task.put("available_tool_list", new JSONArray());
        task.put("mcp_tool_list", toolList);
        task.put("mcp_tool_name", toolNames);
        task.put("render_context", renderContext(credential, model, prompt, system));
        task.put("request_seq", 1);
        task.put("queue_id", null);
        task.put("custom_agent_list", new JSONArray());
        task.put("custom_subagent_info", new JSONObject());
        JSONObject ec = new JSONObject();
        ec.put("disable_parallel_agent", true);
        ec.put("enable_todo_list", true);
        ec.put("enable_core_memory", false);
        ec.put("enable_ask_user_question_tool_user_config", true);
        ec.put("enable_init_command_user_config", false);
        ec.put("enable_chat_memory_user_config", false);
        ec.put("enable_cloud_memory_client_config", false);
        ec.put("disable_exit_plan_mode_tool", true);
        ec.put("visible_session_ids", null);
        ec.put("hooks_configured", false);
        task.put("extra_config", ec);
        task.put("skill_list", new JSONArray());
        task.put("skill_list_changed", false);
        task.put("access_type", 0);
        task.put("is_remote_req", false);
        task.put("mcp_folder_base_path", "");
        task.put("enable_decouple_model_extra_config", true);
        task.put("history_message_limit", 600);
        if (!system.isEmpty()) {
            JSONArray rules = new JSONArray();
            JSONObject rule = new JSONObject();
            rule.put("file_path", "SYSTEM_INSTRUCTIONS.md");
            rule.put("content", system);
            rule.put("rule_type", "always_apply");
            rules.add(rule);
            task.put("raw_rules", rules);
        } else {
            task.put("raw_rules", new JSONArray());
        }
        return task;
    }

    private static JSONObject queryText(String prompt) {
        JSONObject data = new JSONObject();
        data.put("content", prompt);
        JSONObject q = new JSONObject();
        q.put("type", "text");
        q.put("data", data);
        return q;
    }

    /** render_context.variables（0.2.85 variablesOf 逐字段一致） */
    private static JSONObject renderContext(TraeCredentialStore.Credential credential, String model,
                                            String prompt, String system) {
        String today = new java.text.SimpleDateFormat("yyyy-MM-dd").format(new java.util.Date());
        java.text.SimpleDateFormat stampFmt = new java.text.SimpleDateFormat("yyyyMMdd 00:00:00, EEEE");
        stampFmt.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Shanghai"));
        String stamp = stampFmt.format(new java.util.Date());
        JSONObject v = new JSONObject();
        v.put("agent_name", "Agent");
        v.put("agent_type", "solo_agent");
        v.put("is_solo_mode", true);
        v.put("is_in_chat_mode", false);
        v.put("is_in_plan_v2", true);
        v.put("finish_tool_name", "finish");
        v.put("response_can_be_text", true);
        v.put("native_function_call", true);
        v.put("is_auto_mode", false);
        v.put("powered_by", model);
        v.put("date", today);
        v.put("current_time", stamp);
        v.put("user_timezone", "Asia/Shanghai");
        v.put("workspace_folder", "");
        v.put("workspace_folders", "");
        v.put("workspace_rule", "");
        v.put("global_rule", "");
        v.put("left_turns", null);
        v.put("enable_multi_agent_reader", false);
        v.put("sub_agents", null);
        v.put("parent_agent_instruction", null);
        v.put("user_auto_run_prompt", null);
        v.put("custom_agent_prompt", system.isEmpty() ? null : system);
        v.put("system_type", "Windows");
        v.put("locale", "zh-cn");
        v.put("language_settings", "zh-cn");
        v.put("environment_context", "");
        v.put("os_version", "Windows 11 Pro");
        v.put("available_commands", null);
        v.put("actived_environments", "");
        v.put("supported_environments", "");
        v.put("init_env_enabled", "true");
        v.put("has_terminal_info", true);
        v.put("max_terminals_count", 5);
        v.put("available_terminals_count", 0);
        v.put("available_terminals", "<available_terminal>\nNo available terminals. Running command will automatically create a new terminal.\n</available_terminal>");
        v.put("terminal_shell_type", "powershell7+");
        v.put("memory_info", null);
        v.put("project_chat_memory_folder", "");
        v.put("chat_memory_folder", "");
        v.put("project_id_for_chat_memory", "");
        v.put("enable_chat_memory_with_history", false);
        v.put("enable_todo_list", true);
        v.put("empty_todo_list", true);
        v.put("current_filename", "");
        v.put("brand", "Trae");
        v.put("hash_workspace", false);
        v.put("hash_code", 0);
        v.put("hash_file", 0);
        v.put("hash_folder", 0);
        v.put("is_command", false);
        v.put("identifier", "");
        v.put("is_inline_chat", false);
        v.put("badge_clickable", true);
        v.put("workspace_path", "");
        v.put("file_path", null);
        v.put("is_workspace_folder_changed", false);
        v.put("is_worktree", false);
        v.put("home_dir", "");
        v.put("unique_user_id", credential.deviceId == null || credential.deviceId.isEmpty()
                ? String.valueOf(credential.uid) : credential.deviceId);
        v.put("workspace_id", "");
        v.put("user_data_dir", "");
        v.put("skills_dir", null);
        v.put("vm_session_base_dir", null);
        v.put("work_dir", null);
        v.put("upload_dir", null);
        v.put("design_libraries_dir", null);
        v.put("enable_terminal_tool", null);
        v.put("enable_plan_mode", null);
        v.put("language", "");
        v.put("raw_input", prompt);
        v.put("input", prompt);
        v.put("doc_type", "");
        v.put("sandbox_mode_enabled", "true");
        v.put("sandbox_filesystem_config", "");
        v.put("sandbox_network_config", null);
        v.put("ralph_loop_context", null);
        v.put("is_scheduled_task", null);
        JSONObject rc = new JSONObject();
        rc.put("variables", v.toJSONString());
        rc.put("references", new JSONObject());
        return rc;
    }

    /* ==================== 头表（0.2.85 traeAgentV3Headers） ==================== */

    /** agent v3 请求头（含封包 pin/at）；照 xdpool traeAgentV3Headers 逐字段 */
    public static Map<String, String> headers(TraeCredentialStore.Credential c, Sealed sealed) {
        String[] dev = device(c);
        String trace = randomHex(16);
        String span = randomHex(8);
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/json");
        h.put("Accept", "text/event-stream");
        h.put("User-Agent", "TraeClient/TTNet");
        h.put("Authorization", "Cloud-IDE-JWT " + c.accessToken);
        h.put("X-Cloudide-Token", c.accessToken);
        h.put("X-Ide-Token", c.accessToken);
        h.put("X-Uid", c.uid == null ? "" : c.uid);
        h.put("X-App-Id", TraeClient.APP_ID);
        h.put("App-Version", CLIENT_VERSION);
        h.put("X-App-Version", CLIENT_VERSION);
        h.put("X-Ide-Version", CLIENT_VERSION);
        h.put("X-Ide-Version-Code", CLIENT_VERSION_CODE);
        h.put("X-App-Version-Code", CLIENT_VERSION_CODE);
        h.put("X-Ide-Version-Type", "stable");
        h.put("X-Plugin-Channel", "stable_cn");
        h.put("Package-Type", "stable_cn");
        h.put("X-Device-Id", dev[0]);
        h.put("X-Machine-Id", dev[1]);
        h.put("X-Device-Type", "windows");
        h.put("X-Device-Cpu", "Intel");
        h.put("X-OS-Version", "Windows 11 Pro");
        h.put("X-Device-Brand", urlEncode(BRAND));
        h.put("Request-Traffic-Type", "prod");
        h.put("X-User-Region", "CN");
        h.put("X-Harness", "1");
        h.put("X-Bridge-Transport", "aha");
        h.put("X-Agent-Host-Type", "0");
        h.put("X-Lgw-Req-Sdk-Type", "3");
        h.put("X-Custom-Trace-Id", trace);
        h.put("Traceparent", "00-" + trace + "-" + span + "-01");
        h.put("X-Flow-Traceparent", "04-" + trace + "-" + span + "-01");
        h.put("X-Request-Id", "req_" + uuid());
        h.put("X-Trae-Request-Id", uuid());
        h.put("X-Request-Pin", sealed.pin);
        h.put("X-Requested-At", sealed.at);
        h.put("X-Requested-At-Ms", String.valueOf(System.currentTimeMillis()));
        return h;
    }

    private static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    static String randomHex(int nbytes) {
        byte[] b = new byte[nbytes];
        new SecureRandom().nextBytes(b);
        return bytesToHex(b);
    }

    static String uuid() {
        return UUID.randomUUID().toString();
    }
}
