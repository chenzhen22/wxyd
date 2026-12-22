package com.cyz.controller;

import com.cyz.pojo.Result;
import com.cyz.service.ChatBotService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpSession;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * H5 聊天机器人控制器。
 * <p>
 * {@code POST chatbot/chat}（AuthInterceptor 已把 {@code /chatbot/**} 纳入 Session
 * 鉴权清单）；实现 {@link CommController} 走统一切面（traceId/clientIp/耗时日志）。
 * 入参走 body 包装约定（前端 postJSON 发 {@code {body:{...}}}，照
 * WbGatewayManageController 解包）；出参 {@code body.reply} = 模型回答。
 */
@RestController
@Slf4j
public class ChatBotController implements CommController {

    @Autowired
    private ChatBotService chatBotService;

    @PostMapping("chatbot/chat")
    public Result chat(@RequestBody(required = false) Result req, HttpSession session) {
        Result result = Result.getInstance();
        try {
            Map<String, Object> body = body(req);
            @SuppressWarnings("unchecked")
            List<Map<String, String>> messages = (List<Map<String, String>>) body.get("messages");
            String conversationId = body.get("conversationId") == null ? ""
                    : String.valueOf(body.get("conversationId"));
            ChatBotService.ChatResult chatResult = chatBotService.chat(userId(session), conversationId, messages);
            Map<String, Object> out = new HashMap<>();
            out.put("reply", chatResult.reply);
            if (chatResult.bill != null) {
                Map<String, Object> bill = new HashMap<>();
                bill.put("action", chatResult.bill.action == null ? "save" : chatResult.bill.action);
                bill.put("amount", chatResult.bill.amountFen);
                bill.put("category", chatResult.bill.category);
                bill.put("note", chatResult.bill.note);
                if (chatResult.bill.billId != null) {
                    bill.put("id", chatResult.bill.billId);
                }
                out.put("bill", bill);
            }
            result.setBody(out);
        } catch (IllegalArgumentException e) {
            result.setErrorEnum(com.cyz.constant.ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
        } catch (Exception e) {
            log.error("[CHATBOT] 聊天处理异常", e);
            result.setErrorMsg("处理失败，请稍后重试");
            result.setErrorCode("000015");
        }
        return result;
    }

    private static Long userId(HttpSession session) {
        Long id = (Long) session.getAttribute("userId");
        return id == null ? 0L : id;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(Result req) {
        if (req == null || !(req.getBody() instanceof Map)) {
            return new HashMap<>();
        }
        return (Map<String, Object>) req.getBody();
    }
}
