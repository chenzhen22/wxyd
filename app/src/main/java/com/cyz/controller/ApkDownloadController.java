package com.cyz.controller;

import com.cyz.mapper.AppVersionMapper;
import com.cyz.pojo.AppVersion;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.WriterException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Files;
import java.util.EnumMap;
import java.util.Map;

/**
 * APK 匿名下载控制器。
 * 路径前缀 apk（context-path /api → /api/apk/download/{versionName}）。
 * 刻意不在 AuthInterceptor 的 /app/** 拦截范围——安卓 DownloadManager 无 WebView
 * 会话 Cookie，必须匿名；仅按已入库 versionName 定位落盘文件（路径段防护），
 * 未入库版本 404，不泄露目录结构。
 * 支持 HTTP Range/206 断点续传（DownloadManager 网络中断重试用）。
 * 版本检查接口在 AppVersionController（/app/version/check，登录态）。
 * 另提供 /apk/latest（302 → 当前最新版下载，永久链接，发版无需换）与
 * /apk/qrcode.png（把 latest 绝对地址画成二维码，供登录页扫码安装）。
 */
@RestController
@RequestMapping("apk")
@Slf4j
public class ApkDownloadController {

    @Resource
    private AppVersionMapper appVersionMapper;

    /**
     * 最新版下载永久链接：302 跳转到 /apk/download/{当前最新 versionName}。
     * 二维码内容固定指向这里，发布新版后二维码无需更换。
     */
    @GetMapping("latest")
    public void latest(HttpServletResponse response) throws IOException {
        AppVersion v = appVersionMapper.selectLatest();
        if (v == null) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        response.setHeader("Cache-Control", "no-store");
        response.setStatus(HttpServletResponse.SC_MOVED_TEMPORARILY);
        response.setHeader("Location", "/api/apk/download/" + v.getVersionName());
    }

    /**
     * 登录页扫码安装二维码 PNG（300x300）。
     * 内容为按当前请求 Host 动态拼的绝对地址（scheme://host[:port]/api/apk/latest），
     * 便于内网 IP / 域名 / 反代各环境直接扫码可用；无版本记录时 404。
     */
    @GetMapping(value = "qrcode.png", produces = "image/png")
    public void qrcode(HttpServletRequest request, HttpServletResponse response) throws IOException {
        AppVersion v = appVersionMapper.selectLatest();
        if (v == null) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        StringBuilder url = new StringBuilder();
        String scheme = (request.getHeader("X-Forwarded-Proto") != null)
                ? request.getHeader("X-Forwarded-Proto") : request.getScheme();
        url.append(scheme).append("://").append(request.getServerName());
        int port = request.getServerPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        if (!defaultPort) url.append(':').append(port);
        url.append(request.getContextPath()).append("/apk/latest");

        response.setContentType("image/png");
        response.setHeader("Cache-Control", "no-store");
        int size = 300;
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.MARGIN, 2);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        BitMatrix matrix;
        try {
            matrix = new QRCodeWriter().encode(url.toString(), BarcodeFormat.QR_CODE, size, size, hints);
        } catch (WriterException e) {
            log.warn("生成下载二维码失败: url={} {}", url, e.getMessage());
            response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            return;
        }
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < size; x++) {
            for (int y = 0; y < size; y++) {
                img.setRGB(x, y, matrix.get(x, y) ? 0x000000 : 0xFFFFFF);
            }
        }
        try (OutputStream out = response.getOutputStream()) {
            javax.imageio.ImageIO.write(img, "png", out);
            out.flush();
        }
    }

    @GetMapping("download/{versionName}")
    public void download(@PathVariable("versionName") String versionName,
                         @RequestHeader(value = "Range", required = false) String range,
                         HttpServletResponse response) throws IOException {
        if (versionName == null || versionName.contains("/") || versionName.contains("\\") || versionName.contains("..")) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        AppVersion v = null;
        for (AppVersion av : appVersionMapper.selectAll()) {
            if (versionName.equals(av.getVersionName())) { v = av; break; }
        }
        if (v == null) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        File f = new File(v.getApkPath());
        if (!f.isFile()) {
            log.warn("APK 记录存在但文件缺失: code={} path={}", v.getVersionCode(), v.getApkPath());
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        long fileLen = f.length();
        String fileName = "wxyd-" + v.getVersionName() + ".apk";
        long start = 0, end = fileLen - 1;
        if (range != null && range.matches("bytes=\\d+-\\d*")) {
            String[] seg = range.substring(6).split("-", 2);
            start = Long.parseLong(seg[0]);
            if (!seg[1].isEmpty()) end = Math.min(Long.parseLong(seg[1]), fileLen - 1);
            if (start > end || start >= fileLen) {
                response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                response.setHeader("Content-Range", "bytes */" + fileLen);
                return;
            }
            response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            response.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + fileLen);
        }
        long contentLen = end - start + 1;
        response.setContentType("application/vnd.android.package-archive");
        response.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
        response.setHeader("Accept-Ranges", "bytes");
        response.setContentLengthLong(contentLen);

        try (InputStream in = new BufferedInputStream(Files.newInputStream(f.toPath()));
             OutputStream out = response.getOutputStream()) {
            long skipped = 0;
            while (skipped < start) {
                long n = in.skip(start - skipped);
                if (n <= 0) break;
                skipped += n;
            }
            byte[] buf = new byte[64 * 1024];
            long remaining = contentLen;
            while (remaining > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n == -1) break;
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.flush();
        } catch (IOException e) {
            /* 客户端断开（下载取消/断点续传）属正常，不刷错误栈 */
            log.debug("APK 下载中断: {} {}", fileName, e.getMessage());
        }
    }
}
