# 登录页 APP 下载二维码 — 设计（2026-12-01）

## 意图
PC 登录页（`login.html`）展示"扫码安装 APP"二维码，扫码下载**当前最新版** APK，发新版无需更换二维码。

## 方案（已选定：后端生成二维码）
备选：前端 JS 引 qrcode.js 生成（多一个前端库、逻辑分散，弃）。

1. `app/pom.xml` 加 `com.google.zxing:core:3.5.3`。
2. `ApkDownloadController` 扩展两个匿名接口：
   - `GET /api/apk/latest` — `AppVersionMapper.selectLatest()`，302 → `/api/apk/download/{versionName}`；无版本 404。
   - `GET /api/apk/qrcode.png` — 内容为按当前请求拼的绝对地址 `{scheme}://{host[:port]}{contextPath}/apk/latest`，ZXing 画 300×300 PNG（白边），`Cache-Control: no-store`。
3. `login.html` 登录卡片底部加二维码区：小图 + 文案"手机扫码安装 APP / 安卓最新版"，点击可直接下载。
   H5（`h5.html` + `Assets/css/h5.css`）登录卡片底部同款区块，样式走 `--glass-1`/`--border-2`/`--text-*`
   主题变量跟随暗/亮色；App 端不加（App 本身即安装包来源）。
4. 匿名性：`/apk/**` 本不在 AuthInterceptor 拦截范围，无需改配置。

## 非目标
不改版本检查接口；H5 不挂二维码；不加历史版本列表。

## 约束
Java 8 / Boot 2.7.18；单 jar；文件名 `wxyd-{versionName}.apk` 语义不变。
