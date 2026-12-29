package com.cyz.dubbo.controller;

import com.cyz.dubbo.model.CallResult;
import com.cyz.dubbo.model.DubboConfig;
import com.cyz.dubbo.model.DubboRequest;
import com.cyz.dubbo.service.DubboInvoker;
import com.cyz.mapper.mysqlMapper.DubboRequestMapper;
import com.cyz.pojo.Result;
import com.cyz.util.CommUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Dubbo 调用测试工具控制器。
 * <p>
 * 路径前缀 dubbo（wxyd context-path 为 /api，完整路径 /api/dubbo/invoke）。
 * 不实现 CommController，避免被 MockAspect 兜底拦截；鉴权由 AuthInterceptor 的 /dubbo/** 作用域保障。
 * <p>
 * 已保存请求按用户存储于 dubbo_request 表，支持目录分组（folder 空串=根目录）。
 */
@RestController
@RequestMapping("dubbo")
public class DubboController {

    private final DubboInvoker invoker;

    @Autowired
    private DubboRequestMapper dubboRequestMapper;

    /** 目录名/请求名称长度上限（与建表列宽一致） */
    private static final int MAX_FOLDER_LEN = 64;
    private static final int MAX_NAME_LEN = 100;

    @Autowired
    public DubboController(DubboInvoker invoker) {
        this.invoker = invoker;
    }

    @PostMapping("invoke")
    public ResponseEntity<CallResult> invoke(@RequestBody DubboConfig config,
                                             HttpServletRequest request) {
        CallResult cr = new CallResult();
        cr.setConfigId(config.getId());
        cr.setConfigName(config.getName());
        long start = System.currentTimeMillis();
        try {
            Object result = invoker.invoke(config, CommUtils.getClientIp(request));
            cr.setSuccess(true);
            cr.setCostMs(System.currentTimeMillis() - start);
            cr.setResponse(result);
        } catch (Exception e) {
            cr.setSuccess(false);
            cr.setCostMs(System.currentTimeMillis() - start);
            cr.setError(e.toString() + (e.getMessage() != null ? " | " + e.getMessage() : ""));
        }
        return ResponseEntity.ok(cr);
    }

    /* ==================== 已保存请求（按用户） ==================== */

    /** 我的请求列表（含目录字段，前端据此渲染目录树） */
    @GetMapping("requests")
    public Result list(HttpSession session) {
        Result result = Result.getInstance();
        result.setBody(dubboRequestMapper.listByUser(userId(session)));
        return result;
    }

    /**
     * 保存请求（id 为空新建，否则更新；更新会校验归属）。
     * body：name/folder/registryAddress/serviceName/version/timeout/interfaceName/methodName/paramJson[/id]
     */
    @PostMapping("requests/save")
    public Result save(@RequestBody(required = false) Result req, HttpSession session) {
        Result result = Result.getInstance();
        Long uid = userId(session);
        Map<String, Object> body = body(req);
        DubboRequest r = fromBody(body);
        String err = validate(r);
        if (err != null) {
            return fail(result, err);
        }
        Long id = toLong(body.get("id"));
        if (id != null) {
            DubboRequest old = dubboRequestMapper.getById(id);
            if (old == null || !uid.equals(old.getUserId())) {
                return fail(result, "请求不存在或无权操作");
            }
            r.setId(id);
            r.setUserId(uid);
            DubboRequest dup = dubboRequestMapper.getByUserFolderName(uid, r.getFolder(), r.getName());
            if (dup != null && !dup.getId().equals(id)) {
                return fail(result, "该目录下已存在同名请求：" + r.getName());
            }
            dubboRequestMapper.update(r);
            r.setUpdateTime(old.getUpdateTime());
        } else {
            r.setUserId(uid);
            if (dubboRequestMapper.getByUserFolderName(uid, r.getFolder(), r.getName()) != null) {
                return fail(result, "该目录下已存在同名请求：" + r.getName());
            }
            dubboRequestMapper.insert(r);
        }
        result.setBody(dubboRequestMapper.getById(r.getId()));
        return result;
    }

    /** 删除请求（body：id） */
    @PostMapping("requests/delete")
    public Result delete(@RequestBody(required = false) Result req, HttpSession session) {
        Result result = Result.getInstance();
        Map<String, Object> body = body(req);
        Long id = toLong(body.get("id"));
        if (id == null || dubboRequestMapper.delete(id, userId(session)) <= 0) {
            return result.setErrorEnum(com.cyz.constant.ErrorEnum.ERROR000014);
        }
        return result;
    }

    /** 目录改名：目录下所有请求迁移（body：old/new） */
    @PostMapping("folders/rename")
    public Result renameFolder(@RequestBody(required = false) Result req, HttpSession session) {
        Result result = Result.getInstance();
        Map<String, Object> body = body(req);
        String oldFolder = str(body.get("old"));
        String newFolder = normFolder(body.get("new"));
        if (oldFolder == null || oldFolder.isEmpty() || newFolder == null) {
            return fail(result, "目录名不能为空");
        }
        if (newFolder.length() > MAX_FOLDER_LEN) {
            return fail(result, "目录名过长（最多 " + MAX_FOLDER_LEN + " 字）");
        }
        if (oldFolder.equals(newFolder)) {
            return result;
        }
        if (!dubboRequestMapper.listByUser(userId(session)).stream()
                .map(DubboRequest::getFolder).anyMatch(oldFolder::equals)) {
            return fail(result, "目录不存在：" + oldFolder);
        }
        dubboRequestMapper.renameFolder(userId(session), oldFolder, newFolder);
        return result;
    }

    /** 删除目录：目录下请求回落根目录，不删数据（body：folder） */
    @PostMapping("folders/delete")
    public Result deleteFolder(@RequestBody(required = false) Result req, HttpSession session) {
        Result result = Result.getInstance();
        Map<String, Object> body = body(req);
        String folder = str(body.get("folder"));
        if (folder == null || folder.isEmpty()) {
            return fail(result, "目录名不能为空");
        }
        dubboRequestMapper.moveFolderToRoot(userId(session), folder);
        return result;
    }

    /* ==================== 辅助 ==================== */

    private static DubboRequest fromBody(Map<String, Object> body) {
        DubboRequest r = new DubboRequest();
        r.setName(str(body.get("name")));
        r.setFolder(normFolder(body.get("folder")));
        r.setRegistryAddress(str(body.get("registryAddress")));
        r.setServiceName(str(body.get("serviceName")));
        r.setVersion(str(body.get("version")));
        Long timeout = toLong(body.get("timeout"));
        r.setTimeout(timeout == null || timeout <= 0 ? 30000 : timeout.intValue());
        r.setInterfaceName(str(body.get("interfaceName")));
        r.setMethodName(str(body.get("methodName")));
        r.setParamJson(str(body.get("paramJson")));
        return r;
    }

    private static String validate(DubboRequest r) {
        if (r.getName() == null || r.getName().trim().isEmpty()) {
            return "请填写名称";
        }
        if (r.getName().length() > MAX_NAME_LEN) {
            return "名称过长（最多 " + MAX_NAME_LEN + " 字）";
        }
        if (r.getFolder() != null && r.getFolder().length() > MAX_FOLDER_LEN) {
            return "目录名过长（最多 " + MAX_FOLDER_LEN + " 字）";
        }
        return null;
    }

    /** 目录名净化：trim；空串归一为根目录标记 */
    private static String normFolder(Object o) {
        String s = str(o);
        if (s == null) {
            return "";
        }
        s = s.trim();
        return s;
    }

    private static Result fail(Result result, String msg) {
        result.setErrorEnum(com.cyz.constant.ErrorEnum.ERROR000015);
        result.setErrorMsg(msg);
        return result;
    }

    private static Long userId(HttpSession session) {
        Long id = (Long) session.getAttribute("userId");
        return id == null ? 0L : id;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long toLong(Object o) {
        if (o == null) return null;
        if (o instanceof Number) return ((Number) o).longValue();
        try {
            return Long.valueOf(String.valueOf(o));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(Result req) {
        if (req == null || !(req.getBody() instanceof Map)) {
            return new HashMap<>();
        }
        return (Map<String, Object>) req.getBody();
    }
}
