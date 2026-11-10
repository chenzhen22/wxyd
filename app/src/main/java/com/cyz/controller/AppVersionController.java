package com.cyz.controller;

import com.cyz.apk.ApkMetaParser;
import com.cyz.mapper.AppVersionMapper;
import com.cyz.pojo.AppVersion;
import com.cyz.pojo.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.Resource;
import javax.servlet.http.HttpSession;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 安卓 APK 版本管理控制器。
 * 路径前缀 app（context-path /api → /api/app/**），由 AuthInterceptor 的 /app/** 作用域守护（需登录）。
 * 上传/删除仅限管理员（session role == 0，照 ShareFileController.isAdmin）。
 * APK 落盘 {wxyd.apk.dir}/{versionName}/wxyd-{versionName}.apk（默认 /apps/shareFile/apk/...）。
 * 版本策略：新上传 versionCode 必须 > 当前最大；== 当前最大时仅当其本身就是最新版 → 覆盖（修 bug 重发）；
 *          小于最大 → 拒绝（历史版本不可覆盖/回退发布）。
 */
@RestController
@RequestMapping("app/version")
@Slf4j
public class AppVersionController {

    @Value("${wxyd.apk.dir:${wxyd.share.dir:/apps/shareFile}/apk}")
    private String apkDir;

    @Resource
    private AppVersionMapper appVersionMapper;

    private boolean isAdmin(HttpSession session) {
        Integer role = (Integer) session.getAttribute("role");
        return role != null && role == 0;
    }

    /** versionName 路径段/目录名防护（照 ShareFileController.resolve：拒绝 / \ .. 与空） */
    private boolean safeSegment(String s) {
        return s != null && !s.trim().isEmpty() && !s.contains("/") && !s.contains("\\") && !s.contains("..");
    }

    private String md5Hex(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[64 * 1024];
            try (java.io.InputStream in = Files.newInputStream(f.toPath())) {
                int n;
                while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IOException("MD5 计算失败: " + e.getMessage(), e);
        }
    }

    /** 上传 APK（仅管理员）：解析版本号 → 校验递增策略 → 存盘入库 */
    @PostMapping("upload")
    public Result upload(@RequestParam("file") MultipartFile file,
                         @RequestParam(value = "force", defaultValue = "0") Integer force,
                         @RequestParam(value = "remark", required = false) String remark,
                         HttpSession session) {
        Result result = Result.getInstance();
        if (!isAdmin(session)) {
            result.setErrorCode("000003");
            result.setErrorMsg("仅管理员可上传 APK");
            return result;
        }
        if (file == null || file.isEmpty()) {
            result.setErrorCode("000004");
            result.setErrorMsg("请选择 APK 文件");
            return result;
        }
        File tmp = null;
        try {
            tmp = File.createTempFile("wxyd-apk-", ".tmp");
            file.transferTo(tmp);

            ApkMetaParser.ApkMeta meta;
            try {
                meta = ApkMetaParser.parse(tmp);
            } catch (IOException e) {
                log.warn("APK 解析失败(上传者={}): {}", session.getAttribute("username"), e.getMessage());
                result.setErrorCode("000005");
                result.setErrorMsg("APK 解析失败：" + e.getMessage());
                return result;
            }
            if (meta.versionCode <= 0 || !safeSegment(meta.versionName)) {
                result.setErrorCode("000005");
                result.setErrorMsg("APK 版本号无效或含非法字符（versionName=" + meta.versionName + "）");
                return result;
            }

            Integer maxCode = appVersionMapper.selectMaxCode();
            boolean overwrite = false;
            if (maxCode != null && meta.versionCode <= maxCode) {
                if (meta.versionCode == maxCode.intValue()) {
                    /* 同版本：仅当覆盖的就是当前最新版时允许（修 bug 重发同一版本） */
                    overwrite = true;
                } else {
                    result.setErrorCode("000005");
                    result.setErrorMsg("版本号 " + meta.versionCode + ("(code) 不大于当前最新 " + maxCode + "，历史版本不可覆盖，请升级版本号后重新打包"));
                    return result;
                }
            }

            /* 存盘：{apkDir}/{versionName}/wxyd-{versionName}.apk（同版本覆盖） */
            File dir = new File(apkDir, meta.versionName);
            if (!dir.exists() && !dir.mkdirs()) {
                result.setErrorCode("000006");
                result.setErrorMsg("创建版本目录失败：" + dir.getAbsolutePath());
                return result;
            }
            File target = new File(dir, "wxyd-" + meta.versionName + ".apk");
            Files.copy(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            String md5 = md5Hex(target);

            AppVersion v = new AppVersion();
            v.setVersionCode(meta.versionCode);
            v.setVersionName(meta.versionName);
            v.setForceFlag(force != null && force == 1 ? 1 : 0);
            v.setApkPath(target.getAbsolutePath());
            v.setFileSize(target.length());
            v.setMd5(md5);
            v.setRemark(remark == null ? "" : remark);
            Object uid = session.getAttribute("userId");
            v.setCreateUser(uid == null ? "" : String.valueOf(uid));

            if (overwrite) {
                appVersionMapper.updateByCode(v);
            } else {
                appVersionMapper.insert(v);
            }
            log.info("APK 版本{}：code={} name={} size={} 上传者={}",
                    overwrite ? "覆盖" : "发布", meta.versionCode, meta.versionName, target.length(), uid);

            Map<String, Object> body = new HashMap<>(4);
            body.put("versionCode", meta.versionCode);
            body.put("versionName", meta.versionName);
            body.put("overwrite", overwrite);
            result.setBody(body);
            return result;
        } catch (Exception e) {
            log.error("APK 上传失败", e);
            result.setErrorCode("000006");
            result.setErrorMsg("上传失败：" + e.getMessage());
            return result;
        } finally {
            if (tmp != null && tmp.exists() && !tmp.delete()) {
                log.warn("临时文件清理失败: {}", tmp.getAbsolutePath());
            }
        }
    }

    /**
     * 版本检查（登录态）：安卓/H5 携带当前 versionCode 轮询。
     * code >= 最新 → body=null（无需升级）；否则返回最新版 {versionCode,versionName,force,downloadUrl,md5}。
     * downloadUrl 为带 context-path 的相对路径，调用方拼 origin。
     */
    @GetMapping("check")
    public Result check(@RequestParam("code") Integer code) {
        Result result = Result.getInstance();
        if (code == null) {
            result.setErrorCode("000004");
            result.setErrorMsg("缺少 code 参数");
            return result;
        }
        AppVersion latest = appVersionMapper.selectLatest();
        if (latest == null || code >= latest.getVersionCode()) {
            result.setBody(null);
            return result;
        }
        Map<String, Object> body = new HashMap<>(8);
        body.put("versionCode", latest.getVersionCode());
        body.put("versionName", latest.getVersionName());
        body.put("force", latest.getForceFlag());
        body.put("downloadUrl", "/api/apk/download/" + latest.getVersionName());
        body.put("md5", latest.getMd5());
        body.put("remark", latest.getRemark());
        body.put("fileSize", latest.getFileSize());
        result.setBody(body);
        return result;
    }

    /** 版本列表（管理员可见全部；普通登录用户也可列表但通常菜单不可见） */
    @GetMapping("list")
    public Result list(HttpSession session) {
        Result result = Result.getInstance();
        List<AppVersion> list = appVersionMapper.selectAll();
        result.setBody(list);
        return result;
    }

    /** 删除版本（仅管理员）：删记录 + 落盘文件 */
    @PostMapping("delete")
    public Result delete(@RequestBody(required = false) Result req, HttpSession session) {
        Result result = Result.getInstance();
        if (!isAdmin(session)) {
            result.setErrorCode("000003");
            result.setErrorMsg("仅管理员可删除版本");
            return result;
        }
        Long id = null;
        if (req != null && req.getBody() instanceof Map) {
            Object v = ((Map<?, ?>) req.getBody()).get("id");
            id = v == null ? null : Long.valueOf(String.valueOf(v));
        }
        if (id == null) {
            result.setErrorCode("000004");
            result.setErrorMsg("缺少 id");
            return result;
        }
        /* 先查路径删文件（按 apk_path 定位，防误删其它版本目录） */
        AppVersion target = null;
        for (AppVersion av : appVersionMapper.selectAll()) {
            if (id.equals(av.getId())) { target = av; break; }
        }
        if (target == null) {
            result.setErrorCode("000004");
            result.setErrorMsg("版本不存在");
            return result;
        }
        appVersionMapper.deleteById(id);
        if (safeSegment(target.getVersionName())) {
            File f = new File(target.getApkPath());
            if (f.exists() && !f.delete()) log.warn("APK 文件删除失败: {}", target.getApkPath());
        }
        return result;
    }
}
