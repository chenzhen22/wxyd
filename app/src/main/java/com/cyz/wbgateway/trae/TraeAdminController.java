package com.cyz.wbgateway.trae;

import com.cyz.constant.ErrorEnum;
import com.cyz.pojo.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpSession;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TRAE 专属管理端点（粘贴凭据/状态/刷新目录）。
 * <p>
 * 照 QoderAdminController 模式：provider 包内自带管理端点，路径在 /gateway/** 下，
 * 受登录拦截 + 管理员校验保护。refresh_token 只经请求体进来，绝不落日志。
 */
@RestController
@RequestMapping("gateway/admin/trae")
@Slf4j
public class TraeAdminController {

    @Autowired
    private TraeClient traeClient;

    @Autowired
    private TraeProvider traeProvider;

    private boolean notAdmin(HttpSession session) {
        Integer role = (Integer) session.getAttribute("role");
        return role == null || role != 0;
    }

    /** 粘贴 refresh_token：Exchange + GetUserInfo + 落盘，立即生效 */
    @PostMapping("credential")
    public Result saveCredential(@RequestBody(required = false) Result req, HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        Map<String, Object> body = (req != null && req.getBody() instanceof Map)
                ? (Map<String, Object>) req.getBody() : new LinkedHashMap<>();
        // 凭据输入三种形态皆可：IDE 回调整段 URL / 裸 JWT / refresh_token（自动识别）
        String credentialInput = body.get("refreshToken") == null ? "" : String.valueOf(body.get("refreshToken"));
        if (credentialInput.isEmpty() && body.get("credential") != null) {
            credentialInput = String.valueOf(body.get("credential"));
        }
        try {
            TraeCredentialStore.Credential c = traeClient.exchangeFromInput(credentialInput);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("signedIn", true);
            out.put("uid", c.uid);
            out.put("user", c.nickname.isEmpty() ? c.uid : c.nickname);
            out.put("enterpriseId", c.enterpriseId);
            log.info("[TRAE] 管理员粘贴凭据成功：uid={} tenant={}", c.uid, c.enterpriseId);
            result.setBody(traeClient.status());
        } catch (IllegalStateException e) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
            log.warn("[TRAE] 粘贴凭据失败：{}", e.getMessage());
        } catch (Exception e) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("凭据换取失败：" + TraeCredentialStore.brief(e.getMessage()));
            log.warn("[TRAE] 粘贴凭据异常：{}", TraeCredentialStore.brief(e.getMessage()));
        }
        return result;
    }

    /** 状态（登录态/额度/目录来源） */
    @GetMapping("status")
    public Result status(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        result.setBody(traeProvider.status());
        return result;
    }

    /** 手动刷新模型目录 */
    @PostMapping("models/refresh")
    public Result refreshModels(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        traeProvider.refreshCatalog();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("models", traeProvider.catalog().ids().size());
        out.put("catalogSource", traeProvider.catalog().source());
        result.setBody(out);
        return result;
    }
}
