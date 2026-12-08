package com.cyz.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * H5 聊天机器人服务：校验入参后调用内置模型网关（OpenAI 协议，非流式）。
 * <p>
 * 调用模式照 {@code DayInfoAgentService.chat()}：OkHttp + Bearer 网关 Key，
 * 自调 {@code http://127.0.0.1:{port}{context-path}/openai/v1/chat/completions}。
 * Key 存服务端（{@code wxyd.chatbot.gateway-key}），绝不发前端；不传 model
 * （跟随 Key 绑定模型，推荐绑免费模型）、不传 tools。多轮上下文由前端随请求
 * 携带（messages 数组），服务端不持久化。
 * <p>
 * 对外错误一律 {@link IllegalArgumentException}（消息已 sanitize，Controller
 * 直接回给用户）：不透传上游响应体（防厂商名/域名泄露），上游原始错误只进服务端日志。
 */
@Service
@Slf4j
public class ChatBotService {

    /** 网关 Key（须管理员属主；留空=机器人未配置） */
    @Value("${wxyd.chatbot.gateway-key:}")
    private String gatewayKey;

    @Value("${server.port:8090}")
    private int serverPort;

    @Value("${server.servlet.context-path:/api}")
    private String contextPath;

    /** 单请求最大消息条数（前端截 30 条发送，服务端上限放宽到 40 兜底） */
    private static final int MAX_MESSAGES = 40;
    /** 单条消息最大字符数 */
    private static final int MAX_CONTENT_LEN = 8000;
    /** 允许的角色（system 由服务端注入场景不用，前端只发 user/assistant） */
    private static final Set<String> ALLOWED_ROLES = new HashSet<>(Arrays.asList("user", "assistant"));

    private OkHttpClient client;

    @PostConstruct
    void init() {
        client = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(75, TimeUnit.SECONDS)
                .build();
    }

    /**
     * 校验并调网关回答。
     *
     * @param userId         登录用户 id（仅日志）
     * @param conversationId 对话 id（仅日志/追踪，服务端不校验存在性）
     * @param messages       前端携带的上下文（[{role,content}]，最后一条应为当前提问）
     * @return 模型回答文本
     * @throws IllegalArgumentException 消息已 sanitize，可直接展示给用户
     */
    public String chat(Long userId, String conversationId, List<Map<String, String>> messages) {
        if (gatewayKey == null || gatewayKey.trim().isEmpty()) {
            throw new IllegalArgumentException("机器人未配置，请联系管理员");
        }
        validate(messages);
        JSONArray arr = normalize(messages);
        JSONObject payload = new JSONObject();
        payload.put("messages", arr);
        // stream=false：非流式一次返回；不传 model/tools，跟随网关 Key 配置
        payload.put("stream", false);

        Request req = new Request.Builder()
                .url(gatewayChatUrl())
                .header("Authorization", "Bearer " + gatewayKey.trim())
                .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), payload.toJSONString()))
                .build();
        try (Response resp = client.newCall(req).execute()) {
            String text = resp.body() == null ? "" : resp.body().string();
            if (!resp.isSuccessful()) {
                // 原始 body 只进服务端日志；对外不带内容（防上游厂商名/域名泄露）
                log.warn("[CHATBOT] 网关 HTTP {} conv={} resp={}", resp.code(), conversationId, truncate(text, 400));
                throw new IllegalArgumentException("模型服务暂时不可用（HTTP " + resp.code() + "），请稍后重试");
            }
            JSONObject json = JSON.parseObject(text);
            JSONArray choices = json == null ? null : json.getJSONArray("choices");
            if (choices == null || choices.isEmpty()) {
                log.warn("[CHATBOT] 网关响应缺少 choices conv={} resp={}", conversationId, truncate(text, 400));
                throw new IllegalArgumentException("模型服务响应异常，请稍后重试");
            }
            JSONObject first = choices.getJSONObject(0);
            JSONObject message = first == null ? null : first.getJSONObject("message");
            String reply = message == null ? null : message.getString("content");
            if (reply == null || reply.trim().isEmpty()) {
                reply = "";
            }
            log.info("[CHATBOT] user={} conv={} messages={} -> {} chars",
                    userId, conversationId, messages.size(), reply.length());
            return reply;
        } catch (IOException e) {
            log.warn("[CHATBOT] 网关调用失败 conv={}：{}", conversationId, e.getMessage());
            throw new IllegalArgumentException("模型服务暂时不可用，请稍后重试");
        }
    }

    /**
     * 转发前归一化（Anthropic 协议约束：消息序列必须 user 开头、相邻角色交替）：
     * <ul>
     *   <li>前端 slice(-30) 的窗口可能以 assistant 开头（奇数长度历史）——丢开头 assistant；</li>
     *   <li>发送失败重试会产生连续 user——合并相邻同角色（后者覆盖前者？不：拼接，保内容）。</li>
     * </ul>
     * 合并用换行拼接而非丢弃，避免静默丢用户内容；极端情况全被丢弃时补一条占位 user，
     * 保证序列永远非空且 user 开头。
     */
    private JSONArray normalize(List<Map<String, String>> messages) {
        List<Map<String, String>> list = new ArrayList<>(messages);
        while (!list.isEmpty() && !"user".equals(list.get(0).get("role"))) {
            list.remove(0);
        }
        JSONArray arr = new JSONArray();
        String lastRole = null;
        for (Map<String, String> m : list) {
            String role = m.get("role");
            String content = m.get("content") == null ? "" : m.get("content");
            if (role.equals(lastRole)) {
                // 连续同角色：拼进上一条（换行分隔），保持严格交替
                if (!arr.isEmpty()) {
                    JSONObject prev = arr.getJSONObject(arr.size() - 1);
                    String merged = (prev.getString("content") == null ? "" : prev.getString("content"))
                            + (prev.getString("content") == null || prev.getString("content").isEmpty() ? "" : "\n")
                            + content;
                    prev.put("content", merged);
                }
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("role", role);
            o.put("content", content);
            arr.add(o);
            lastRole = role;
        }
        if (arr.isEmpty()) {
            // 理论不可达（validate 保证最后一条可为 assistant 但首条 user 必存在）——防御
            JSONObject o = new JSONObject();
            o.put("role", "user");
            o.put("content", "你好");
            arr.add(o);
        }
        return arr;
    }

    /** 入参校验：条数/角色/长度白名单，超限即拒（防滥用/防 prompt 注入超长体） */
    private void validate(List<Map<String, String>> messages) {
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("消息不能为空");
        }
        if (messages.size() > MAX_MESSAGES) {
            throw new IllegalArgumentException("消息条数超限（最多 " + MAX_MESSAGES + " 条）");
        }
        for (int i = 0; i < messages.size(); i++) {
            Map<String, String> m = messages.get(i);
            if (m == null) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条消息为空");
            }
            String role = m.get("role");
            if (!ALLOWED_ROLES.contains(role)) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条消息 role 非法");
            }
            String content = m.get("content");
            // user 消息必须非空（提问）；assistant 允许空（上游偶发空回复是合法历史形态，
            // 拒收会让整段对话永久卡死——历史里空 assistant 无法被用户清除）
            if ("user".equals(role) && (content == null || content.trim().isEmpty())) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条消息内容为空");
            }
            if (content != null && content.length() > MAX_CONTENT_LEN) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条消息超过 " + MAX_CONTENT_LEN + " 字符");
            }
        }
    }

    /** 内置网关自调地址（同 JVM 内 127.0.0.1 回环） */
    private String gatewayChatUrl() {
        String ctx = contextPath == null ? "" : contextPath.trim();
        return "http://127.0.0.1:" + serverPort + ctx + "/openai/v1/chat/completions";
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
