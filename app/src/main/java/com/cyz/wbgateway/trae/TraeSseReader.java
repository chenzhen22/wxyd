package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyz.wbgateway.WbUpstreamException;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * TRAE SOLO SSE 解析：event/data 成对缓冲、空行分发。
 *
 * <pre>
 * event:output      data:{"response":"增量","reasoning_content":"思考","tool_calls":[...]|null}
 * event:token_usage data:{"prompt_tokens":..,"completion_tokens":..}
 * event:done        data:{"finish_reason":"stop"}
 * event:error       data:{"code":4008,"message":"quota exceeded"}
 * </pre>
 *
 * 转成 OpenAI 风格 chunk 交给网关双协议输出；error 事件在读取阶段即抛分类异常
 * （open 阶段 prefetch 时网关可换模型/换 provider，出字后只能中断）。
 */
public class TraeSseReader {

    private final BufferedReader in;

    public TraeSseReader(BufferedReader in) {
        this.in = in;
    }

    /** 下一个 chunk（EOF 返回 null）；error 事件抛 WbUpstreamException */
    public JSONObject next() throws IOException, WbUpstreamException {
        String line;
        String event = "";
        String data = "";
        while ((line = in.readLine()) != null) {
            String t = line.trim();
            if (t.isEmpty()) {
                // 空行分发：event/data 成对消费
                if (event.isEmpty() && data.isEmpty()) continue;
                JSONObject chunk = dispatch(event, data);
                event = "";
                data = "";
                if (chunk != null) return chunk;
                continue;
            }
            if (t.startsWith("event:")) {
                event = t.substring(6).trim();
            } else if (t.startsWith("data:")) {
                data = t.substring(5).trim();
            }
            // 其它行（注释/心跳）忽略
        }
        // 流结束但最后一帧没跟空行：尽力分发
        if (!event.isEmpty() || !data.isEmpty()) {
            JSONObject chunk = dispatch(event, data);
            if (chunk != null) return chunk;
        }
        return null;
    }

    private JSONObject dispatch(String event, String data) throws WbUpstreamException {
        if (event.isEmpty()) return null;
        JSONObject raw = null;
        if (!data.isEmpty() && !"[DONE]".equals(data)) {
            try {
                raw = JSONObject.parseObject(data);
            } catch (Exception ignore) {
                return null;    // 解不出的帧跳过（SOLO 偶发心跳/半包）
            }
        }
        switch (event) {
            case "output":
                return outputChunk(raw);
            case "token_usage":
                return usageChunk(raw);
            case "done":
                return doneChunk(raw);
            case "error":
                throw errorEvent(raw, data);
            default:
                return null;    // 未知事件忽略
        }
    }

    private JSONObject outputChunk(JSONObject raw) {
        if (raw == null) return null;
        String content = raw.getString("response");
        String reasoning = raw.getString("reasoning_content");
        JSONArray toolCalls = normalizeToolCalls(raw.getJSONArray("tool_calls"));
        if ((content == null || content.isEmpty())
                && (reasoning == null || reasoning.isEmpty())
                && (toolCalls == null || toolCalls.isEmpty())) return null;
        JSONObject delta = new JSONObject();
        if (content != null && !content.isEmpty()) delta.put("content", content);
        if (reasoning != null && !reasoning.isEmpty()) delta.put("reasoning_content", reasoning);
        if (toolCalls != null && !toolCalls.isEmpty()) delta.put("tool_calls", toolCalls);
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("delta", delta);
        JSONArray choices = new JSONArray();
        choices.add(choice);
        JSONObject chunk = new JSONObject();
        chunk.put("choices", choices);
        return chunk;
    }

    /** xdpool normalizeTraeToolCalls：function_call→function，删 namespace/partial_arguments */
    static JSONArray normalizeToolCalls(JSONArray calls) {
        if (calls == null || calls.isEmpty()) return null;
        JSONArray out = new JSONArray();
        for (int i = 0; i < calls.size(); i++) {
            JSONObject c = calls.getJSONObject(i);
            if (c == null) continue;
            JSONObject copy = new JSONObject(c);
            if (copy.containsKey("function_call")) {
                Object fc = copy.remove("function_call");
                if (fc instanceof JSONObject && !copy.containsKey("function")) {
                    copy.put("function", fc);
                }
            }
            JSONObject fn = copy.getJSONObject("function");
            if (fn != null) {
                fn.remove("namespace");
                fn.remove("partial_arguments");
            }
            if (copy.containsKey("index")) copy.put("index", copy.getIntValue("index"));
            out.add(copy);
        }
        return out.isEmpty() ? null : out;
    }

    private JSONObject usageChunk(JSONObject raw) {
        if (raw == null) return null;
        long prompt = raw.getLongValue("prompt_tokens");
        long completion = raw.getLongValue("completion_tokens");
        JSONObject usage = new JSONObject();
        usage.put("prompt_tokens", prompt);
        usage.put("completion_tokens", completion);
        usage.put("total_tokens", prompt + completion);
        JSONObject chunk = new JSONObject();
        chunk.put("choices", new JSONArray());
        chunk.put("usage", usage);
        return chunk;
    }

    private JSONObject doneChunk(JSONObject raw) {
        String finish = raw == null ? "stop" : raw.getString("finish_reason");
        if (finish == null || finish.isEmpty()) finish = "stop";
        if ("length".equalsIgnoreCase(finish)) finish = "length";
        else if ("tool_calls".equalsIgnoreCase(finish) || "function_call".equalsIgnoreCase(finish)) finish = "tool_calls";
        else finish = "stop";
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        JSONObject delta = new JSONObject();
        choice.put("delta", delta);
        choice.put("finish_reason", finish);
        JSONArray choices = new JSONArray();
        choices.add(choice);
        JSONObject chunk = new JSONObject();
        chunk.put("choices", choices);
        return chunk;
    }

    /** error 事件 → 分类异常（xdpool classifyTraeError 业务标记优先） */
    private WbUpstreamException errorEvent(JSONObject raw, String data) {
        String code = raw == null ? "" : String.valueOf(raw.get("code"));
        String message = raw == null || raw.getString("message") == null ? "" : raw.getString("message");
        String detail = message.isEmpty() ? data : message;
        if (detail.length() > 300) detail = detail.substring(0, 300);
        String kind;
        // 1005 + plan = 套餐限额；4008/quota = 配额耗尽 → hard_credit
        if ("1005".equals(code) && (message.contains("plan") || data.contains("plan"))) {
            kind = WbUpstreamException.KIND_HARD_CREDIT;
        } else if ("4008".equals(code) || message.toLowerCase().contains("quota")
                || data.toLowerCase().contains("quota") || "exceeded the quota".equalsIgnoreCase(message)) {
            kind = WbUpstreamException.KIND_HARD_CREDIT;
        } else if ("4011".equals(code)) {
            kind = WbUpstreamException.KIND_SOFT_RATE;
        } else {
            kind = WbUpstreamException.KIND_CLIENT;
        }
        return new WbUpstreamException(kind, 0, "模型服务 上游失败：" + detail);
    }

    /** 非 2xx HTTP 响应分类（xdpool classifyTraeError：session-dead 标记 → 状态码 → 业务码） */
    public static WbUpstreamException classify(int httpStatus, String body) {
        String lower = body == null ? "" : body.toLowerCase();
        String kind;
        if ((body != null && body.contains("1005") && lower.contains("plan"))) {
            kind = WbUpstreamException.KIND_HARD_CREDIT;
        } else if (body != null && (body.contains("4008") || lower.contains("quota")
                || lower.contains("exceeded the quota"))) {
            kind = WbUpstreamException.KIND_HARD_CREDIT;
        } else if (body != null && body.contains("4011")) {
            kind = WbUpstreamException.KIND_SOFT_RATE;
        } else if (httpStatus == 401 || httpStatus == 403) {
            kind = WbUpstreamException.KIND_SESSION_DEAD;
        } else if (httpStatus == 404) {
            kind = WbUpstreamException.KIND_NOT_FOUND;
        } else if (httpStatus >= 500) {
            kind = WbUpstreamException.KIND_SERVER;
        } else if (httpStatus >= 400) {
            kind = WbUpstreamException.KIND_CLIENT;
        } else {
            kind = WbUpstreamException.KIND_SERVER;
        }
        String detail = body == null || body.isEmpty() ? "HTTP " + httpStatus : body;
        if (detail.length() > 200) detail = detail.substring(0, 200);
        return new WbUpstreamException(kind, 0, "模型服务 上游失败（HTTP " + httpStatus + "）：" + detail);
    }

    /** SSE error 事件的业务码分类（与 classify 的业务码规则一致；HTTP 层恒 200） */
    static WbUpstreamException classifyBusiness(String code, String message) {
        String lower = message == null ? "" : message.toLowerCase();
        String kind;
        if ("1005".equals(code) && lower.contains("plan")) {
            kind = WbUpstreamException.KIND_HARD_CREDIT;
        } else if ("4008".equals(code) || lower.contains("quota") || "exceeded the quota".equalsIgnoreCase(message)) {
            kind = WbUpstreamException.KIND_HARD_CREDIT;
        } else if ("4011".equals(code)) {
            kind = WbUpstreamException.KIND_SOFT_RATE;
        } else {
            kind = WbUpstreamException.KIND_CLIENT;
        }
        String detail = (message == null || message.isEmpty() ? "code=" + code : message);
        if (detail.length() > 300) detail = detail.substring(0, 300);
        return new WbUpstreamException(kind, 0, "模型服务 上游失败：" + detail);
    }
}
