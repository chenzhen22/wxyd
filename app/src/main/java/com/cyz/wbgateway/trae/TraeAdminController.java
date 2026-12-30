package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSONObject;
import com.cyz.constant.ErrorEnum;
import com.cyz.pojo.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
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

    /** 个人版功能总开关（wxyd.trae.personal.enabled，默认开） */
    @Value("${wxyd.trae.personal.enabled:true}")
    private boolean personalEnabled;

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

    /** 状态（登录态/额度/目录来源，双槽结构：enterprise/personal 子表 + 顶层兼容字段） */
    @GetMapping("status")
    public Result status(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        result.setBody(traeProvider.status());
        return result;
    }

    /**
     * 个人版粘贴降级入口（扫码登录不可用时的备用通道）：body.credential（兼容 refreshToken key）。
     * 三种形态皆可：IDE 回调整段 URL / 裸 JWT / refresh_token（自动识别，最终落个人槽或企业槽）。
     */
    @PostMapping("personal/credential")
    public Result savePersonalCredential(@RequestBody(required = false) Result req, HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        if (!personalEnabled) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("个人版功能已禁用（wxyd.trae.personal.enabled=false）");
            return result;
        }
        Map<String, Object> body = (req != null && req.getBody() instanceof Map)
                ? (Map<String, Object>) req.getBody() : new LinkedHashMap<>();
        String credentialInput = body.get("credential") == null ? "" : String.valueOf(body.get("credential"));
        if (credentialInput.isEmpty() && body.get("refreshToken") != null) {
            credentialInput = String.valueOf(body.get("refreshToken"));
        }
        try {
            TraeCredentialStore.Credential c = traeClient.exchangePersonalInput(credentialInput);
            log.info("[TRAE] 管理员粘贴个人版凭据成功：uid={}", c.uid);
            result.setBody(traeProvider.status());
        } catch (IllegalStateException e) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
            log.warn("[TRAE] 粘贴个人版凭据失败：{}", e.getMessage());
        } catch (Exception e) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("个人版凭据换取失败：" + TraeCredentialStore.brief(e.getMessage()));
            log.warn("[TRAE] 粘贴个人版凭据异常：{}", TraeCredentialStore.brief(e.getMessage()));
        }
        return result;
    }

    /* ==================== 个人版扫码登录 ==================== */

    @Autowired
    private TraePersonalLoginService personalLoginService;

    @Autowired
    private TraeStorageDecryptService storageDecryptService;

    /**
     * 个人版凭据提取（storage.json 解密通道）：管理员把 TRAE IDE 本机
     * %APPDATA%/Trae CN/User/globalStorage/storage.json 全文粘贴进来，
     * 服务端解密 iCubeAuthInfo://icube.cloudide 取 accessToken/refreshToken，
     * 直接落个人槽（走 ingestPersonalParsed，与扫码回调同一落点）。
     * 解密原文只在内存流转：不落盘、不写日志（日志仅打结果与密文长度）。
     */
    @PostMapping("personal/extract")
    public Result extractPersonalCredential(@RequestBody(required = false) Result req, HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        if (!personalEnabled) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("个人版功能已禁用（wxyd.trae.personal.enabled=false）");
            return result;
        }
        Map<String, Object> body = (req != null && req.getBody() instanceof Map)
                ? (Map<String, Object>) req.getBody() : new LinkedHashMap<>();
        String storageText = body.get("storageJson") == null ? "" : String.valueOf(body.get("storageJson"));
        if (storageText.isEmpty() && body.get("credential") != null) {
            // 兼容：直接粘贴密文单行（base64）也行
            storageText = "{\"iCubeAuthInfo://icube.cloudide\":" + String.valueOf(body.get("credential")).trim() + "}";
        }
        try {
            JSONObject userInfo = storageDecryptService.extractCloudideAuth(storageText);
            JSONObject tokens = storageDecryptService.extractTokens(userInfo);
            String uid = String.valueOf(tokens.getString("userId"));
            boolean directJwt = Boolean.TRUE.equals(body.get("directJwt"))
                    || "true".equalsIgnoreCase(String.valueOf(body.get("directJwt")));
            TraeCredentialStore.Credential c;
            if (directJwt) {
                // JWT 直用（跳过 Exchange 轮换）：实测 Exchange 轮换出的 AT 触发 U002 风控，
                // IDE 原始 token 走 agent v3 曾 200。同时保留 RT 供后续续期兜底。
                c = traeClient.ingestPersonalParsed("", tokens.getString("accessToken"), uid, "",
                        TraeClient.CLIENT_ID_IDE34);
                c.refreshToken = tokens.getString("refreshToken");
                TraeCredentialStore.save(TraeCredentialStore.PERSONAL_FILE, TraeCredentialStore.toPayload(c));
                log.info("[TRAE] 管理员 storage.json 提取（JWT 直用不轮换）：uid={}", c.uid);
            } else {
                // RT 来自真 IDE（3.4.x PKCE 流）→ 绑定 IDE34 client；换 token 必须同 client
                c = traeClient.ingestPersonalParsed(
                        tokens.getString("refreshToken"), tokens.getString("accessToken"), uid, "",
                        TraeClient.CLIENT_ID_IDE34);
            }
            log.info("[TRAE] 管理员 storage.json 提取个人版凭据成功：uid={} 密文长度={}",
                    c.uid, storageText.length());
            result.setBody(traeProvider.status());
        } catch (IllegalStateException e) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
            log.warn("[TRAE] storage.json 提取失败：{}", e.getMessage());
        } catch (Exception e) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("凭据提取失败：" + TraeCredentialStore.brief(e.getMessage()));
            log.warn("[TRAE] storage.json 提取异常：{}", TraeCredentialStore.brief(e.getMessage()));
        }
        return result;
    }

    /** 个人版扫码登录：生成登录 URL（指纹先落盘 + state 注册） */
    @PostMapping("personal/login")
    public Result personalLogin(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        if (!personalEnabled) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("个人版功能已禁用（wxyd.trae.personal.enabled=false）");
            return result;
        }
        try {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("loginUrl", personalLoginService.startLogin());
            result.setBody(out);
            log.info("[TRAE] 个人版扫码登录 URL 已生成");
        } catch (IllegalStateException e) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
            log.warn("[TRAE] 个人版扫码登录发起失败：{}", e.getMessage());
        }
        return result;
    }

    /**
     * 个人版扫码回调（TRAE 授权页 redirect 落地）：<b>不做管理员校验</b>——浏览器跳转
     * 无 Session 上下文保证，靠预置 state（10 分钟有效、单次消费）防伪造。
     * query 含 token 等秘密：本端点任何日志只打结果，绝无 query 内容。
     */
    @GetMapping(value = "personal/callback", produces = "text/html;charset=utf-8")
    @ResponseBody
    public String personalCallback(HttpServletRequest request, HttpServletResponse response) {
        // 原始 query 整串传入，勿经 Spring 参数绑定解码二次破坏
        String query = request.getQueryString() == null ? "" : request.getQueryString();
        String fullUrl = request.getRequestURL().toString() + "?" + query;
        try {
            personalLoginService.consumeCallback(fullUrl);
            log.info("[TRAE] 个人版回调成功");
            return "<html><body style=\"font-family:sans-serif;text-align:center;padding-top:80px;\">"
                    + "<h2>TRAE 个人版授权成功</h2><p>可关闭此页</p></body></html>";
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "未知错误" : e.getMessage();
            log.warn("[TRAE] 个人版回调失败：{}", TraeCredentialStore.brief(msg));
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return "<html><body style=\"font-family:sans-serif;text-align:center;padding-top:80px;\">"
                    + "<h2>TRAE 授权失败</h2><p>" + htmlEscape(msg) + "</p></body></html>";
        }
    }

    private static String htmlEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** 个人版手动签到（状态查询 + 领取，幂等）；与定时 Job 同一 TraeClient 链路 */
    @PostMapping("personal/checkin")
    public Result personalCheckin(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            TraeClient.CheckinStatus s = traeClient.checkinStatus(TraeClient.Slot.PERSONAL);
            if (!s.enabled) {
                out.put("message", "签到活动未开启");
            } else if (s.checkedIn) {
                out.put("message", "今日已签（+" + s.dailyCredit + "）");
                out.put("checkedIn", true);
            } else {
                Map<String, Object> r = traeClient.checkinClaim(TraeClient.Slot.PERSONAL);
                out.put("claim", r);
                out.put("message", Boolean.TRUE.equals(r.get("ok"))
                        ? "已领取（+" + s.dailyCredit + "）" : "领取失败：" + r.get("message"));
                out.put("checkedIn", Boolean.TRUE.equals(r.get("ok")));
            }
            log.info("[TRAE] 个人版手动签到：{}", out.get("message"));
        } catch (Exception e) {
            out.put("message", "异常：" + TraeCredentialStore.brief(e.getMessage()));
            log.warn("[TRAE] 个人版手动签到异常：{}", TraeCredentialStore.brief(e.getMessage()));
        }
        result.setBody(out);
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
