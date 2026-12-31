package com.cyz.ops;

import com.cyz.config.Sm4KeyHolder;
import com.cyz.constant.ErrorEnum;
import com.cyz.mapper.mysqlMapper.MysqlMapper;
import com.cyz.pojo.Result;
import com.cyz.pojo.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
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
import org.springframework.web.multipart.MultipartFile;

import javax.servlet.http.HttpSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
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

    @Autowired
    private MysqlMapper mysqlMapper;

    @Autowired
    private Sm4KeyHolder sm4KeyHolder;

    /** 终端页上传文件默认落盘目录（等价 rz） */
    @Value("${wxyd.ops.upload-dir:/apps/project/wxyd/uploads}")
    private String uploadDir;

    private boolean notAdmin(HttpSession session) {
        if (session == null) return true;
        Integer role = (Integer) session.getAttribute("role");
        return role == null || role != 0;
    }

    /* ==================== 总览 / 服务 ==================== */

    /** 存活探针：前端每 5 秒轮询；能收到任何 HTTP 响应（含 401）即代表应用在运行 */
    @GetMapping("ping")
    public Result ping() {
        return Result.getInstance();
    }

    /**
     * 当前登录用户身份（username + role）。
     * <p>
     * 唯一不要求管理员身份的 ops 端点（登录由 AuthInterceptor 统一拦截）：
     * 运维台前端据此在初始化最前面拦截非管理员（role != 0 跳回工作台），
     * 工作台顶栏「运维台」入口据此按角色显隐。
     */
    @GetMapping("whoami")
    public Result whoami(HttpSession session) {
        Result result = Result.getInstance();
        if (session == null || session.getAttribute("userId") == null) {
            return result.setErrorEnum(ErrorEnum.ERROR000014);
        }
        Map<String, Object> body = new HashMap<>();
        body.put("username", session.getAttribute("username"));
        body.put("role", session.getAttribute("role"));
        result.setBody(body);
        return result;
    }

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

    /* ==================== WSL 终端 ==================== */

    /** 生成终端 WebSocket 一次性令牌（30 秒有效，用后即焚；签发即视为打开终端，审计 terminal:open） */
    @GetMapping("terminal-token")
    public Result terminalToken(HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        long start = System.currentTimeMillis();
        audit(session, "terminal:open", "", "ok", start);
        Map<String, Object> body = new HashMap<>();
        body.put("token", OpsTerminalWsServer.newToken());
        result.setBody(body);
        return result;
    }

    /** 在 WSL 后台执行 bash 命令（终端页；body：{"command":"...","timeout":30000}，命令全文入审计） */
    @PostMapping("shell/exec")
    public Result shellExec(@RequestBody(required = false) Map<String, Object> raw, HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        Map<String, Object> body = body(raw);
        String command = str(body.get("command"));
        String timeout = str(body.get("timeout"));
        long start = System.currentTimeMillis();
        if (command == null || command.trim().isEmpty()) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("命令不能为空");
            return result;
        }
        try {
            Map<String, Object> r = opsService.execShell(command, timeout);
            audit(session, "shell:exec",
                    command.length() > 2000 ? command.substring(0, 2000) : command,
                    "ok", start);
            result.setBody(r);
        } catch (IllegalArgumentException e) {
            audit(session, "shell:exec", command, "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
        } catch (Exception e) {
            audit(session, "shell:exec", command, "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("命令执行失败：" + e.getMessage());
        }
        return result;
    }

    /* ==================== 文件上传 / 下载（等价 rz / sz） ==================== */

    /** 上传文件到 WSL（终端页等价 rz；multipart，默认落盘 wxyd.ops.upload-dir） */
    @PostMapping("upload")
    public Result upload(@RequestParam("file") MultipartFile file,
                         @RequestParam(value = "dir", required = false) String dir,
                         HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        long start = System.currentTimeMillis();
        if (file == null || file.isEmpty()) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("文件为空");
            return result;
        }
        String name = file.getOriginalFilename();
        if (name != null) {
            int idx = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
            if (idx >= 0) name = name.substring(idx + 1);
        }
        if (name == null || name.trim().isEmpty() || name.contains("..")) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("文件名非法");
            return result;
        }
        String targetDir = (dir == null || dir.trim().isEmpty()) ? uploadDir : dir.trim();
        if (targetDir.contains("..")) {
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("目录参数非法");
            return result;
        }
        try {
            Path dirPath = Paths.get(targetDir);
            Files.createDirectories(dirPath);
            Path target = dirPath.resolve(name);
            Files.copy(file.getInputStream(), target, StandardCopyOption.REPLACE_EXISTING);
            audit(session, "file:upload",
                    targetDir + "/" + name + " (" + file.getSize() + "B)", "ok", start);
            Map<String, Object> body = new HashMap<>();
            body.put("path", target.toString());
            body.put("size", file.getSize());
            result.setBody(body);
        } catch (Exception e) {
            audit(session, "file:upload", targetDir + "/" + name, "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("上传失败：" + e.getMessage());
        }
        return result;
    }

    /** 终端下载类接口的统一 JSON 错误体 */
    private ResponseEntity<Resource> jsonError(HttpStatus status, String msg) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ByteArrayResource(("{\"errorCode\":\"000015\",\"errorMsg\":\"" + msg + "\"}")
                        .getBytes(StandardCharsets.UTF_8)));
    }

    /** 下载 WSL 文件到本机（终端页等价 sz；path 为 WSL 上的文件绝对路径） */
    @GetMapping("download")
    public ResponseEntity<Resource> download(@RequestParam("path") String path, HttpSession session) {
        if (notAdmin(session)) {
            return jsonError(HttpStatus.FORBIDDEN, "无权操作");
        }
        long start = System.currentTimeMillis();
        if (path == null || path.trim().isEmpty()) {
            return jsonError(HttpStatus.BAD_REQUEST, "path 参数为空");
        }
        try {
            Path p = Paths.get(path.trim()).normalize();
            if (!Files.isRegularFile(p)) {
                audit(session, "file:download", path, "fail", start);
                return jsonError(HttpStatus.NOT_FOUND, "文件不存在或不是普通文件：" + path);
            }
            String fname = p.getFileName().toString();
            String encoded = URLEncoder.encode(fname, "UTF-8").replace("+", "%20");
            Resource resource = new InputStreamResource(Files.newInputStream(p));
            audit(session, "file:download", path, "ok", start);
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename*=UTF-8''" + encoded)
                    .body(resource);
        } catch (Exception e) {
            audit(session, "file:download", path, "fail", start);
            return jsonError(HttpStatus.INTERNAL_SERVER_ERROR, "下载失败：" + e.getMessage());
        }
    }

    /* ==================== 高危操作密码校验 ==================== */

    /**
     * 校验当前登录管理员的密码（关机等高危操作的二次确认）。
     * 复用 queryUserPwdById + SM4 解密比对，不新增 SQL；审计只记结果，绝不记录密码本体。
     */
    @PostMapping("verify-password")
    public Result verifyPassword(@RequestBody(required = false) Map<String, Object> raw, HttpSession session) {
        Result result = Result.getInstance();
        if (notAdmin(session)) return result.setErrorEnum(ErrorEnum.ERROR000014);
        String password = str(body(raw).get("password"));
        long start = System.currentTimeMillis();
        try {
            Object uid = session.getAttribute("userId");
            long userId = uid instanceof Number ? ((Number) uid).longValue() : 0L;
            User u = mysqlMapper.queryUserPwdById(userId);
            if (u == null || u.getPassword() == null) {
                throw new IllegalArgumentException("当前账号无密码（可能为第三方登录账号），无法校验");
            }
            String storedPlain = sm4KeyHolder.decrypt(u.getPassword());
            if (!storedPlain.equals(password == null ? "" : password)) {
                throw new IllegalArgumentException("密码错误");
            }
            audit(session, "password:verify", "", "ok", start);
            Map<String, Object> body = new HashMap<>();
            body.put("verified", true);
            result.setBody(body);
        } catch (IllegalArgumentException e) {
            audit(session, "password:verify", "", "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg(e.getMessage());
        } catch (Exception e) {
            audit(session, "password:verify", "", "fail", start);
            result.setErrorEnum(ErrorEnum.ERROR000015);
            result.setErrorMsg("密码校验失败：" + e.getMessage());
        }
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
