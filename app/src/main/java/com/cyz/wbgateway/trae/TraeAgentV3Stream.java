package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyz.wbgateway.WbUpstreamException;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * agent v3 SSE → OpenAI chunk 流（xdpool agentV3Events 的 Java 移植）。
 * <p>
 * 事件语义：{@code thought}/{@code output}/{@code message} 带正文与思考增量；
 * {@code tool_call} 分片按 id 聚合、{@code run_mcp} 拆包（mergeArgs/unwrapCall）；
 * {@code turn_completion}/{@code done} 收敛 finish；缺 turn_completion 或完全无
 * 输出按错误返回（对齐 0.2.85）。
 * <p>
 * 输出形态对齐既有 {@link TraeSseReader}：OpenAI choices.delta 增量 chunk +
 * 最终 tool_calls block-end（聚合完整参数）+ usage + finish_reason 帧。
 * 「已出字后的错误只能中断」由 {@link TraeStream} 既有包装保证。
 */
public class TraeAgentV3Stream {

    private final BufferedReader in;
    private final java.util.Set<String> declaredTools;

    /** 单个 tool-call 聚合状态 */
    private static final class Call {
        final int index;
        final String id;
        String name = "";
        final List<Object> pieces = new ArrayList<>();
        boolean announced;

        Call(int index, String id) {
            this.index = index;
            this.id = id;
        }
    }

    private static final class TextBlock {
        final int index;
        final String kind;
        String text = "";

        TextBlock(int index, String kind) {
            this.index = index;
            this.kind = kind;
        }
    }

    private final List<TextBlock> blocks = new ArrayList<>();
    private final Map<String, Call> calls = new LinkedHashMap<>();
    private final List<Integer> toolOrder = new ArrayList<>();
    private int nextIndex;
    private String finishReason = "";
    private boolean done;
    private boolean sawEvent;
    private long promptTokens = -1;
    private long completionTokens = -1;
    private JSONArray ahead = new JSONArray();   // 待吐出的 chunk 队列（onEvent 产出）
    private int aheadPos;
    private String bufferLine = "";              // SSE 跨行缓冲残余

    public TraeAgentV3Stream(BufferedReader in, List<String> declaredToolNames) {
        this.in = in;
        this.declaredTools = new java.util.HashSet<>();
        if (declaredToolNames != null) this.declaredTools.addAll(declaredToolNames);
    }

    /** 下一个 OpenAI chunk（EOF 返回 null）；error 事件抛 WbUpstreamException */
    public JSONObject next() throws IOException, WbUpstreamException {
        while (true) {
            if (aheadPos < ahead.size()) return ahead.getJSONObject(aheadPos++);
            if (done) {
                // 收敛：tool_calls 聚合块 → text 块 → reasoning 块 → usage → finish
                ahead = finalChunks();
                aheadPos = 0;
                if (aheadPos < ahead.size()) return ahead.getJSONObject(aheadPos++);
                return null;
            }
            String line = in.readLine();
            if (line == null) {
                // 流结束但没等到 turn_completion：对齐 0.2.85 按错误处理
                if (sawEvent) {
                    throw new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0,
                            "agent task ended before its turn did");
                }
                throw new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0,
                        "agent task returned no events");
            }
            String t = line.trim();
            if (t.isEmpty()) {
                // 空行 = 帧边界（data 可能多行拼接）
                if (!bufferLine.isEmpty()) {
                    sawEvent = true;
                    onEvent(currentEvent, bufferLine);
                    bufferLine = "";
                }
                continue;
            }
            if (t.startsWith("event:")) {
                // 新事件开始；若上一个事件攒了 data 未遇到空行（罕见），先分发
                if (!bufferLine.isEmpty()) {
                    sawEvent = true;
                    onEvent(currentEvent, bufferLine);
                    bufferLine = "";
                }
                currentEvent = t.substring(6).trim();
            } else if (t.startsWith("data:")) {
                bufferLine += t.substring(5).trim();
            }
            // 其它行（id:/注释/心跳）忽略
        }
    }

    private String currentEvent = "";

    /** 单事件处理：产出 chunk 追加到 ahead */
    private void onEvent(String event, String data) throws WbUpstreamException {
        if (event == null || event.isEmpty()) return;
        JSONObject d = null;
        if (data != null && !data.isEmpty()) {
            try {
                d = JSONObject.parseObject(data);
            } catch (Exception ignore) {
                d = null;
            }
        }
        if (d == null) d = new JSONObject();

        if ("error".equals(event)) {
            String code = d.getString("code") == null ? "" : d.getString("code");
            String message = d.getString("message") == null ? "" : d.getString("message");
            throw TraeSseReader.classifyBusiness(code, message);
        }

        if ("thought".equals(event) || "output".equals(event) || "message".equals(event)) {
            String reasoning = d.getString("reasoning_content") == null ? "" : d.getString("reasoning_content");
            if (!reasoning.isEmpty()) {
                TextBlock block = blockOf("reasoning");
                if (block.text.isEmpty()) emitBlockStart(block.index, "reasoning_content");
                block.text += reasoning;
                emitDelta(block.index, null, reasoning, null);
            }
            String said = "thought".equals(event) ? d.getString("thought")
                    : d.getString("response") != null ? d.getString("response") : d.getString("content");
            if (said != null && !said.isEmpty()) {
                TextBlock block = blockOf("text");
                if (block.text.isEmpty()) emitBlockStart(block.index, "content");
                block.text += said;
                emitDelta(block.index, said, null, null);
            }
            return;
        }

        if ("tool_call".equals(event)) {
            String id = trim(d.getString("toolcall_id") != null ? d.getString("toolcall_id")
                    : d.getString("tool_call_id") != null ? d.getString("tool_call_id") : d.getString("toolCallId"));
            String name = trim(d.getString("tool_name") != null ? d.getString("tool_name") : d.getString("name"));
            if (id.isEmpty() && name.isEmpty()) return;
            String key = !id.isEmpty() ? id : "name:" + name;
            Call call = calls.get(key);
            if (call == null) {
                call = new Call(nextIndex++, !id.isEmpty() ? id : TraeAgentV3.uuid());
                calls.put(key, call);
            }
            if (!name.isEmpty()) call.name = name;
            Object args = d.get("arguments") != null ? d.get("arguments") : d.get("args");
            String fragment = args == null ? "" : args instanceof String ? (String) args : JSON.toJSONString(args);
            if (!fragment.isEmpty()) call.pieces.add(args);
            if (!call.announced && !call.name.isEmpty()) {
                call.announced = true;
                toolOrder.add(call.index);
                emitToolCallStart(call.index, call.id, call.name, fragment);
            } else if (call.announced) {
                emitToolCallDelta(call.index, fragment);
            }
            return;
        }

        if ("token_usage".equals(event)) {
            JSONObject u = d.getJSONObject("usage") != null ? d.getJSONObject("usage") : d;
            long p = u.getLongValue("prompt_tokens");
            long c = u.getLongValue("completion_tokens");
            if (p > 0 || c > 0) {
                promptTokens = p;
                completionTokens = c;
            }
            return;
        }

        if ("turn_completion".equals(event) || "done".equals(event) || "chat_done".equals(event)) {
            done = true;
            String fr = d.getString("finish_reason");
            if (fr != null && !fr.isEmpty()) finishReason = fr;
        }
        // 其它事件忽略
    }

    private TextBlock blockOf(String kind) {
        for (TextBlock b : blocks) {
            if (b.kind.equals(kind)) return b;
        }
        TextBlock b = new TextBlock(nextIndex++, kind);
        blocks.add(b);
        return b;
    }

    private void emitBlockStart(int index, String contentKey) {
        // block-start 帧对网关无意义（OpenAI delta 直接流）——留空队列占位
    }

    private void emitDelta(int index, String content, String reasoning, JSONArray toolCalls) {
        JSONObject delta = new JSONObject();
        if (content != null && !content.isEmpty()) delta.put("content", content);
        if (reasoning != null && !reasoning.isEmpty()) delta.put("reasoning_content", reasoning);
        if (toolCalls != null && !toolCalls.isEmpty()) delta.put("tool_calls", toolCalls);
        if (delta.isEmpty()) return;
        ahead.add(chunkOf(delta, null));
    }

    private void emitToolCallStart(int index, String id, String name, String argsFragment) {
        JSONArray tc = new JSONArray();
        JSONObject one = new JSONObject();
        one.put("index", index);
        JSONObject fn = new JSONObject();
        fn.put("name", name);
        fn.put("arguments", argsFragment == null ? "" : argsFragment);
        one.put("id", id);
        one.put("function", fn);
        tc.add(one);
        JSONObject delta = new JSONObject();
        delta.put("tool_calls", tc);
        ahead.add(chunkOf(delta, null));
    }

    private void emitToolCallDelta(int index, String fragment) {
        if (fragment == null || fragment.isEmpty()) return;
        JSONArray tc = new JSONArray();
        JSONObject one = new JSONObject();
        one.put("index", index);
        JSONObject fn = new JSONObject();
        fn.put("arguments", fragment);
        one.put("function", fn);
        tc.add(one);
        JSONObject delta = new JSONObject();
        delta.put("tool_calls", tc);
        ahead.add(chunkOf(delta, null));
    }

    /** 帧构造：choices[0].delta */
    private static JSONObject chunkOf(JSONObject delta, String finishReason) {
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("delta", delta);
        if (finishReason != null) choice.put("finish_reason", finishReason);
        JSONArray choices = new JSONArray();
        choices.add(choice);
        JSONObject chunk = new JSONObject();
        chunk.put("choices", choices);
        return chunk;
    }

    /** 流收敛块：tool_calls 聚合（run_mcp 拆包后）+ usage + finish 帧 */
    private JSONArray finalChunks() {
        JSONArray out = new JSONArray();
        // tool_calls：按声明顺序聚合完整参数（mergeArgs + unwrapCall）
        for (int index : toolOrder) {
            Call call = null;
            for (Call c : calls.values()) {
                if (c.index == index) {
                    call = c;
                    break;
                }
            }
            if (call == null) continue;
            JSONObject merged = unwrapCall(call.name, mergeArgs(call.pieces), declaredTools);
            if (merged.getString("name") == null || merged.getString("name").isEmpty()) continue;
            JSONArray tc = new JSONArray();
            JSONObject one = new JSONObject();
            one.put("index", call.index);
            one.put("id", call.id);
            JSONObject fn = new JSONObject();
            fn.put("name", merged.getString("name"));
            fn.put("arguments", JSON.toJSONString(merged.get("args")));
            one.put("function", fn);
            tc.add(one);
            JSONObject delta = new JSONObject();
            delta.put("tool_calls", tc);
            out.add(chunkOf(delta, null));
        }
        // usage 帧
        if (promptTokens >= 0 || completionTokens >= 0) {
            JSONObject usage = new JSONObject();
            usage.put("prompt_tokens", Math.max(0, promptTokens));
            usage.put("completion_tokens", Math.max(0, completionTokens));
            usage.put("total_tokens", Math.max(0, promptTokens) + Math.max(0, completionTokens));
            JSONObject u = new JSONObject();
            u.put("choices", new JSONArray());
            u.put("usage", usage);
            out.add(u);
        }
        // finish 帧
        String finish = "stop";
        if (!toolOrder.isEmpty() || "tool_calls".equals(finishReason)) finish = "tool_calls";
        else if ("length".equals(finishReason)) finish = "length";
        JSONObject f = new JSONObject();
        JSONObject delta = new JSONObject();
        f.put("choices", new JSONArray());
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finish);
        f.getJSONArray("choices").add(choice);
        out.add(f);
        return out;
    }

    /** mergeArgs（xdpool traeAgentV3MergeArgs）：字符串分片聚合，非字符串一次发全 */
    static JSONObject mergeArgs(List<Object> pieces) {
        Map<String, Object[]> slots = new LinkedHashMap<>();   // name → {text|null, isText}
        Map<String, StringBuilder> texts = new LinkedHashMap<>();
        Map<String, Object> raws = new LinkedHashMap<>();
        Map<String, Boolean> isText = new LinkedHashMap<>();
        for (Object piece : pieces) {
            JSONObject obj = null;
            if (piece instanceof String) {
                try {
                    obj = JSONObject.parseObject((String) piece);
                } catch (Exception ignore) {
                    continue;
                }
            } else if (piece instanceof JSONObject) {
                obj = (JSONObject) piece;
            }
            if (obj == null) continue;
            for (String name : obj.keySet()) {
                Object value = obj.get(name);
                if (value instanceof String) {
                    String s = (String) value;
                    if (s.isEmpty()) continue;
                    StringBuilder sb = texts.get(name);
                    if (sb == null) {
                        sb = new StringBuilder();
                        texts.put(name, sb);
                        isText.put(name, true);
                    }
                    // xdpool 语义：新片段以已累计文本开头（上游重发全文）→ 覆盖；否则拼接
                    String accumulated = sb.toString();
                    String next = !accumulated.isEmpty() && s.startsWith(accumulated) ? s : accumulated + s;
                    sb.setLength(0);
                    sb.append(next);
                } else {
                    raws.put(name, value);
                    isText.put(name, false);
                }
            }
        }
        JSONObject out = new JSONObject();
        for (String name : isText.keySet()) {
            if (Boolean.TRUE.equals(isText.get(name))) out.put(name, texts.get(name).toString());
            else if (raws.containsKey(name)) out.put(name, raws.get(name));
        }
        return out;
    }

    /** unwrapCall（xdpool traeAgentV3UnwrapCall）：run_mcp 拆包出真实工具名与参数 */
    static JSONObject unwrapCall(String name, JSONObject args, Set<String> declared) {
        JSONObject out = new JSONObject();
        if (!"run_mcp".equals(name) || args == null) {
            out.put("name", name);
            out.put("args", args == null ? new JSONObject() : args);
            return out;
        }
        String inner = trim(args.getString("tool_name") != null ? args.getString("tool_name") : args.getString("name"));
        if (inner.isEmpty()) {
            out.put("name", name);
            out.put("args", args);
            return out;
        }
        if (!declared.contains(inner) && inner.startsWith("client_") && declared.contains(inner.substring(7))) {
            inner = inner.substring(7);
        }
        Object callArgs = args.get("args") != null ? args.get("args") : args.get("arguments");
        if (callArgs instanceof String) {
            try {
                callArgs = JSONObject.parseObject((String) callArgs);
            } catch (Exception e) {
                JSONObject wrapped = new JSONObject();
                wrapped.put("arguments", callArgs);
                callArgs = wrapped;
            }
        }
        out.put("name", inner);
        out.put("args", callArgs instanceof JSONObject ? callArgs : new JSONObject());
        return out;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
