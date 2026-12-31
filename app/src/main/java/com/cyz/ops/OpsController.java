package com.cyz.ops;

import com.cyz.constant.ErrorEnum;
import com.cyz.pojo.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 运维管理台控制器（/api/ops/**，AuthInterceptor 鉴权 + 仅管理员 role==0）。
 * <p>
 * 不实现 CommController，避免被 MockAspect 兜底拦截。
 * 所有写操作（重启 / 清日志 / 备份 / 恢复）均写 ops_audit 审计（action、脱敏 params、result、cost_ms）。
 * POST 请求体兼容两种形状：直接 {"name":"mysql"} 或包一层 Result 的 {"body":{"name":"mysql"}}。
 */
@RestController
@RequestMapping("ops")
@Slf4j
public class OpsController {

    @Autowired
    private OpsService opsService;

    @Autowired
    private OpsAuditService auditService;

    /** 审计列表默认返回条数（上限见 OpsAuditService 的 wxyd.ops.audit-limit-max） */
    @Value("${wxyd.ops.audit-limit-default:100}")
    private int auditLimitDefault;

    private boolean notAdmin(HttpSession session) {
        if (session == null) return true;
        Integer role = (Integer) session.getAttribute("role");
        return role == null || role != 0;
    }

    /* ==================== 总览 / 服务 ==================== */

    /** 总览：应用/MySQL/隧道/系统资源/JVM/保活 聚合状态 */
    @GetMapping("overview")
    public Result overview(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        result.setBody(opsService.overview());
        return result;
    }

    /** 服务明细列表 */
    @GetMapping("service/list")
    public Result serviceList(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        result.setBody(opsService.serviceList());
        return result;
    }

    /** 重启服务（body：{"name":"mysql"|"cloudflared"|"app"}） */
    @PostMapping("service/restart")
    public Result restart(@RequestBody(required = false) Map<String, Object> raw, HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        Map<String, Object> body = body(raw);
        String name = str(body.get("name"));
        long start = System.currentTimeMillis();
        String params = "name=" + (name == null ? "" : name);
        if (!"mysql".equals(name) && !"cloudflared".equals(name) && !"app".equals(name)) {
            audit(session, "restart:" + (name == null ? "" : name), params, "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("不支持的服务名：" + name + "（仅支持 app/mysql/cloudflared）");
            return result;
        }
        try {
            Map<String, Object> r = opsService.restart(name);
            boolean ok = Boolean.TRUE.equals(r.get("ok")) || Boolean.TRUE.equals(r.get("accepted"));
            audit(session, "restart:" + name, params, ok ? "ok" : "fail", start);
            result.setBody(r);
        } catch (Exception e) {
            audit(session, "restart:" + name, params, "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
        }
        return result;
    }

    /* ==================== 日志 ==================== */

    /** 日志查询（source=app|mysql|cloudflared，tail 默认 200 上限 2000，level/keyword 过滤） */
    @GetMapping("logs")
    public Result logs(@RequestParam(value = "source", required = false) String source,
                       @RequestParam(value = "tail", required = false) String tail,
                       @RequestParam(value = "level", required = false) String level,
                       @RequestParam(value = "keyword", required = false) String keyword,
                       HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        try {
            result.setBody(opsService.logs(source, tail, level, keyword));
        } catch (IllegalArgumentException e) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
        }
        return result;
    }

    /** 下载 nohup.out 原始内容 */
    @GetMapping("logs/download")
    public ResponseEntity<byte[]> downloadLogs(HttpSession session) {
        if (notAdmin(session)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"errorCode\":\"000014\",\"errorMsg\":\"无权操作\"}"
                            .getBytes(StandardCharsets.UTF_8));
        }
        try {
            byte[] data = opsService.downloadAppLog();
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"nohup.out\"")
                    .body(data);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(("{\"errorCode\":\"000015\",\"errorMsg\":\"" + brief(e.getMessage()) + "\"}")
                            .getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 清空 nohup.out（body：{"confirm":"CLEAR"}） */
    @PostMapping("logs/clear")
    public Result clearLogs(@RequestBody(required = false) Map<String, Object> raw, HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        Map<String, Object> body = body(raw);
        String confirm = str(body.get("confirm"));
        long start = System.currentTimeMillis();
        if (!"CLEAR".equals(confirm)) {
            audit(session, "logs:clear", "confirm=" + (confirm == null ? "" : confirm), "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("确认词不正确，请输入 CLEAR");
            return result;
        }
        try {
            Map<String, Object> r = opsService.clearAppLog();
            boolean ok = Boolean.TRUE.equals(r.get("cleared"));
            audit(session, "logs:clear", "confirm=CLEAR", ok ? "ok" : "fail", start);
            result.setBody(r);
        } catch (Exception e) {
            audit(session, "logs:clear", "confirm=CLEAR", "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
        }
        return result;
    }

    /* ==================== 数据库备份 / 恢复 ==================== */

    /** 备份列表 */
    @GetMapping("backup/list")
    public Result backupList(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        result.setBody(opsService.backupList());
        return result;
    }

    /** 立即备份 */
    @PostMapping("backup/run")
    public Result backupRun(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        long start = System.currentTimeMillis();
        try {
            Map<String, Object> r = opsService.backup();
            audit(session, "backup:run", "file=" + r.get("file"), "ok", start);
            result.setBody(r);
        } catch (Exception e) {
            audit(session, "backup:run", "", "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
        }
        return result;
    }

    /** 从备份恢复（body：{"file":"wxyd_xxx.sql","confirm":"RESTORE"}） */
    @PostMapping("backup/restore")
    public Result backupRestore(@RequestBody(required = false) Map<String, Object> raw, HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        Map<String, Object> body = body(raw);
        String file = str(body.get("file"));
        String confirm = str(body.get("confirm"));
        long start = System.currentTimeMillis();
        String params = "file=" + (file == null ? "" : file) + ",confirm=" + (confirm == null ? "" : confirm);
        if (!"RESTORE".equals(confirm)) {
            audit(session, "backup:restore", params, "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("确认词不正确，请输入 RESTORE");
            return result;
        }
        try {
            Map<String, Object> r = opsService.restore(file);
            audit(session, "backup:restore", params, "ok", start);
            result.setBody(r);
        } catch (Exception e) {
            audit(session, "backup:restore", params, "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
        }
        return result;
    }

    /* ==================== 审计 ==================== */

    /** 审计列表（limit 默认 wxyd.ops.audit-limit-default，上限 wxyd.ops.audit-limit-max） */
    @GetMapping("audit/list")
    public Result auditList(@RequestParam(value = "limit", required = false) String limitStr, HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        int limit = auditLimitDefault;
        if (limitStr != null && !limitStr.trim().isEmpty()) {
            try {
                limit = Integer.parseInt(limitStr.trim());
            } catch (NumberFormatException e) {
                result.setErrorEnum(ErrorEnum.ERROR000015);
                result.setErrorMsg("limit 参数非法：" + limitStr);
                return result;
            }
        }
        result.setBody(auditService.list(limit));
        return result;
    }

    /* ==================== 辅助 ==================== */

    /** 写审计（操作人取自 session；失败只告警不影响主流程） */
    private void audit(HttpSession session, String action, String params, String result, long startMs) {
        try {
            Object uid = session == null ? null : session.getAttribute("userId");
            Object uname = session == null ? null : session.getAttribute("username");
            long userId = uid instanceof Number ? ((Number) uid).longValue() : 0L;
            String username = uname == null ? "" : String.valueOf(uname);
            auditService.record(userId, username, action, params, result,
                    (int) (System.currentTimeMillis() - startMs));
        } catch (Exception e) {
            log.warn("[OPS] 审计记录失败 action={}：{}", action, e.getMessage());
        }
    }

    /** 兼容两种请求体：直接对象 或 {"body":{...}}（Result 包装） */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(Map<String, Object> raw) {
        if (raw == null) return new HashMap<>();
        Object b = raw.get("body");
        if (b instanceof Map) return (Map<String, Object>) b;
        return raw;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String brief(String msg) {
        if (msg == null) return "";
        String s = msg.replace("\\", "\\\\").replace("\"", "\\\"").replaceAll("[\\r\\n]+", " ");
        return s.length() > 200 ? s.substring(0, 200) : s;
    }
}
