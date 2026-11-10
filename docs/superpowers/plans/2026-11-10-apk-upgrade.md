# APK 升级功能 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 服务端 APK 版本管理（上传解析入库）+ 安卓内置升级检查（强制/非强制弹窗下载安装）+ PC 管理员「版本控制」页。

**Architecture:** 纯 Java AXML 解析器读 APK versionCode/Name → `app_version` 表；匿名下载接口供原生 DownloadManager；H5 `ajaxSuccess` 节流调 check 并经 `WxydNative` JS 桥转发原生弹窗；原生 SharedPreferences 记「不再提示」。

**Tech Stack:** Spring Boot 2.7 / MyBatis / Java 8；Android WebView + DownloadManager + FileProvider（Kotlin，JDK 17 编译：`JAVA_HOME=/home/apps/tools/jdk-17.0.21+9 ./gradlew ...`）；jQuery 3.7.1。

**Spec:** `docs/superpowers/specs/2026-11-10-apk-upgrade-design.md`

## Global Constraints

- Java 8 语法（服务端），构建 `mvn -pl app -am clean package -DskipTests`。
- 仓库无测试框架（`app/src/test` 不存在）：服务端验证用 `ApkMetaParser.main()` 自检 + `mvn package` 编译通过 + 接口 curl 冒烟；每任务仍先写自检再实现。
- 统一响应 `com.cyz.pojo.Result`，`Result.getInstance()` + `setErrorCode("000003")`（权限类）模式照 ShareFileController。
- 版本策略：上传 code 必须 > 当前最大；== 当前最大仅当其为最新版时可覆盖；更小拒绝。历史版本不可覆盖。
- APK 落盘 `${wxyd.share.dir}/apk/{versionName}/`（默认 `/apps/shareFile/apk/{versionName}/`）。
- 鉴权：`/app/**` 加入 InterceptorConfig 白名单；`/apk/download/**` 保持匿名（不加）。
- 下发下载 URL 必须含 context-path `/api`。
- H5/桌面端 JS 改动必须同步升 `?v=` 版本号。
- 文档 `docs/superpowers/specs/2026-11-10-apk-upgrade-design.md` 与代码同一 commit 提交。

## Review Focus

1. **AXML 解析对未来 APK 的鲁棒性**：非标准/混淆 APK 解析失败时上传接口返回明确错误，绝不入库脏数据 → Task 1 自检含截断字节流用例。
2. **路径穿越**：`/apk/download/{versionName}` 的路径段含 `..`/`/`/`\` 必须拒绝（照 ShareFileController.resolve）→ Task 3 冒烟 curl 用例。
3. **匿名下载不泄露目录结构**：下载仅按 versionName 定位已入库文件，未入库版本 404 → Task 3。
4. **强制升级不可绕过**：原生弹窗 setCancelable(false)+返回键拦截；H5 强制态拦截 `api()` 发请求 → Task 5/6。
5. **「不再提示」跨端一致**：H5 忽略经 JS 桥写原生 SharedPreferences，冷启动不重弹 → Task 5/6。

---

### Task 1: ApkMetaParser（AXML 解析器）+ main 自检

**Files:**
- Create: `app/src/main/java/com/cyz/apk/ApkMetaParser.java`

**Interfaces:**
- Produces: `public static ApkMeta parse(File apk) throws IOException`；`public static class ApkMeta { public int versionCode; public String versionName; }`；`public static void main(String[] args)`（args[0]=apk 路径，打印 `code=<> name=<>`，解析失败 exit 1）

- [ ] **Step 1: 写自检入口**：`main()` 读 zip 条目 `AndroidManifest.xml`（JarFile），解析 AXML：定位 string pool 与 resource map，沿 XML 树找 `<manifest>` 元素的 `versionCode`(int 属性, 0x0101021b) 与 `versionName`(string 属性, 0x0101021c)。实现 ~150 行：`Chunk` 头跳过（RES_XML_TYPE 0x0003 → string pool 0x0001 → resource map 0x0180/直接 start-element 0x0102），START_ELEMENT 事件流里匹配 `manifest` 名称索引，读其 ATTRIBUTE 集合（attr name 索引→string pool 或 resource id 0x0101021b/0x0101021c，类型 INT=0x10 / STRING=0x03）。解析失败抛 `IOException("APK manifest 解析失败: " + cause)`。
- [ ] **Step 2: 验证自检失败态**：`javac -encoding UTF-8 ApkMetaParser.java && java ApkMetaParser /dev/null` → exit 1 且报解析失败（先写 main 骨架后此步应失败，实现后通过；若实现先于验证，调整顺序无妨，最终状态为本步通过）
- [ ] **Step 3: 用现有 release APK 验证**：`java ApkMetaParser android/app/build/outputs/apk/release/app-release.apk` → 输出 `code=3 name=0.2.1`
- [ ] **Step 4: 截断流用例**：`head -c 500 android/app/build/outputs/apk/release/app-release.apk > /tmp/trunc.apk && java ApkMetaParser /tmp/trunc.apk` → exit 1 非异常栈裸崩（IOException 带消息）
- [ ] **Step 5: Commit** `feat(apk): 纯 Java AXML 解析器读取 APK versionCode/versionName`

### Task 2: app_version 表 + V33 迁移 + AppVersionController（上传/列表/删除）

**Files:**
- Create: `app/src/main/resources/sql/V33__app_version.sql`
- Create: `app/src/main/java/com/cyz/controller/AppVersionController.java`
- Modify: `app/src/main/java/com/cyz/config/InterceptorConfig.java`（addInterceptors 列表加 `"/app/**"`）
- Modify: `app/src/main/java/com/cyz/config/DataInitializer.java`（MENU_SEED desktop 段加 `{"appVersion", "desktop", "版本控制", "📦", "#/appVersion", "141", "1", "0"}`）

**Interfaces:**
- Consumes: `ApkMetaParser.parse(File)`（Task 1）
- Produces: REST——POST `app/version/upload`(multipart: file,force,remark)、GET `app/version/list`、POST `app/version/delete`(body {body:{id}})；表 `app_version`(id, version_code, version_name, force, apk_path, file_size, md5, remark, create_time, create_user, UNIQUE uk_code)；实体 `com.cyz.pojo.AppVersion`（id/versionCode/versionName/force/apkPath/fileSize/md5/remark/createTime/createUser，MyBatis mapUnderscoreToCamelCase 直接映射，本任务内联注解 SQL `@Insert/@Select/@Delete` 于 controller 内 Mapper 接口，照 MysqlMapper 风格新建 `com.cyz.mapper.AppVersionMapper`）

- [ ] **Step 1: 写 V33 SQL**：建表语句（见 spec §表结构，`force` 列名用反引号）+ menu_item seed：`INSERT INTO menu_item (menu_key,platform,name,icon,hash_url,sort_no,admin_only,fixed) VALUES ('appVersion','desktop','版本控制','📦','#/appVersion',141,1,0) ON DUPLICATE KEY UPDATE deleted=0;`（列名先 `SHOW COLUMNS FROM menu_item` 核对再写）
- [ ] **Step 2: 建 Mapper + 实体 + Controller**：`AppVersionMapper`（`insert`、`updateById`、`selectAllOrderByCodeDesc`、`selectMaxCode`、`selectByCode`、`deleteById`）；`AppVersionController` 参照 ShareFileController：`isAdmin(session)`(role==0) 校验 upload/delete；upload 流程——MultipartFile→临时文件→`ApkMetaParser.parse`→校验 code（>maxCode 放行；==maxCode 时按 code 查已有记录且其必须是最新则覆盖：删旧文件+updateById+复用目录；<maxCode 或解析失败→错误 Result）→存 `{apkDir}/{versionName}/wxyd-{versionName}.apk`（`wxyd.apk.dir:${wxyd.share.dir}/apk`，mkdirs）→算 md5→入库。目录写法用 versionName 前做同名 resolve 防护（拒绝 / \ ..）。
- [ ] **Step 3: InterceptorConfig 加 `/app/**`**（保持 `/apk/**` 不加）
- [ ] **Step 4: 编译验证**：`mvn -pl app -am clean package -DskipTests` → BUILD SUCCESS
- [ ] **Step 5: Commit** `feat(apk): app_version 表+上传/列表/删除接口+菜单注册`

### Task 3: check + 匿名下载接口（Range 支持）

**Files:**
- Modify: `app/src/main/java/com/cyz/controller/AppVersionController.java`

**Interfaces:**
- Consumes: Task 2 的 Mapper
- Produces: GET `app/version/check?code=N`（登录态，Result body: `{versionCode,versionName,force,downloadUrl,md5}` 或 body=null）；GET `apk/download/{versionName}`（匿名，200 全量 / 206 Range / 404 未入库，`Content-Disposition: attachment; filename="wxyd-{v}.apk"`；downloadUrl=`/api/apk/download/{versionName}` 相对路径，由 H5/原生拼 host）

- [ ] **Step 1: 实现 check**：`selectMaxCode` 与参数比较，`code >= max` 返回 body=null；否则返回最新版元数据。注意 check 在 `/app/**` 拦截范围内自动要求登录，无需额外代码。
- [ ] **Step 2: 实现匿名下载**：独立 `@RequestMapping("apk")` controller（同文件或新文件 `ApkDownloadController`，不加 CommController）；versionName 经 resolve 防护（Task 2 同款）；Range 头解析 `bytes=start-end`→`setStatus(206)`+`Content-Range`，无 Range→全量流式（照 ShareFileController.download 缓冲 64K）。
- [ ] **Step 3: 编译** `mvn -pl app -am package -DskipTests` → SUCCESS
- [ ] **Step 4: 冒烟（启动 jar 后）**：`curl -s "http://localhost:8090/api/apk/download/0.2.1" -o /tmp/d.apk -w "%{http_code}"`→200；`curl -s -H "Range: bytes=0-99" -w "%{http_code}" -o /tmp/d2.apk <同url>`→206 且 100 字节；`curl -s -w "%{http_code}" "http://localhost:8090/api/apk/download/..%2Fetc"`→400/404；未登录 `curl "http://localhost:8090/api/app/version/check?code=1"`→401 JSON
- [ ] **Step 5: Commit** `feat(apk): 版本检查+匿名下载接口(Range断点续传)`

### Task 4: PC「版本控制」页

**Files:**
- Create: `app/src/main/resources/static/Assets/js/appversion.js`
- Modify: `app/src/main/resources/static/api.html`（module-box `id="appVersion"` + `<script src="Assets/js/appversion.js?v=1">`）
- Modify: `app/src/main/resources/static/Assets/js/index.js`（showPage 加 `if (target === "appVersion" && window.AppVersion) AppVersion.init();`）

**Interfaces:**
- Consumes: Task 2/3 REST
- Produces: `window.AppVersion = { init: function() }`（幂等，首次加载列表）

- [ ] **Step 1: api.html 加 module-box**：结构照 shareFile 卡片（page-title 版本控制 + 上传卡片：`<input type="file" accept=".apk">` + force checkbox + remark input + 上传按钮 + 解析结果回显 span + 列表卡片 table：版本/大小/时间/强制/备注/删除）。脚本引用升 index.js 无改动则不升（有改动则 `index.js?v=14`）。
- [ ] **Step 2: appversion.js**：`$.ajax url:"app/version/upload"` FormData(processData:false, contentType:false)；上传成功 toast 回显 versionName；列表渲染；删除 confirm 后 POST。样式类复用 cert-card/btn-main。
- [ ] **Step 3: 手工验证**：部署 jar 后 PC 登录超管 → 菜单出现「版本控制」→ 上传 `android/app/build/outputs/apk/release/app-release.apk` → 列表显示 0.2.1/3，`/apps/shareFile/apk/0.2.1/` 有文件
- [ ] **Step 4: Commit** `feat(apk): PC 版本控制页(上传/列表/删除)`

### Task 5: H5 升级检查 + JS 桥

**Files:**
- Modify: `app/src/main/resources/static/Assets/js/h5.js`
- Modify: `app/src/main/resources/static/h5.html`（`h5.js?v=23`）

**Interfaces:**
- Consumes: Task 3 check 接口；`window.WxydNative`（Task 6 提供 `checkUpdate(json)` / `ignoreUpdate(code)` / `getVersionCode()`）
- Produces: `H5State.forceUpdating`；全局节流检查器（每 20 次 ajaxSuccess 或 60s 一次）

- [ ] **Step 1: api() 拦截**：`api()` 开头 `if (H5State.forceUpdating) return $.Deferred().reject().promise();`
- [ ] **Step 2: 检查器**：模块顶部 `var H5Update = { last: 0, count: 0 }`；在既有 `$(document).ajaxSuccess` 处 count++，count>=20 或距 last>60s → 调 `app/version/check?code=` + (`window.WxydNative ? WxydNative.getVersionCode() : 0`)；body 非空：有 WxydNative → `WxydNative.checkUpdate(JSON.stringify(body))`；无 → 页顶提示条 + `<a href=downloadUrl>`（host 用 `location.origin` 拼）。响应 body 带 force=0 时若原生支持 ignoreUpdate，则「不再提示」勾选点击时调 `WxydNative.ignoreUpdate(body.versionCode)`。命中后 60s 内不重复弹（记 last 提示 versionCode）。
- [ ] **Step 3: 语法验证** `node --check h5.js`；版本号 v=23
- [ ] **Step 4: Commit** `feat(h5): 安卓升级检查桥接(节流+强制拦截+浏览器降级)`

### Task 6: 安卓 UpdateManager + 权限 + 下载安装

**Files:**
- Create: `android/app/src/main/java/com/cyz/wxyd/UpdateManager.kt`
- Modify: `android/app/src/main/AndroidManifest.xml`（`REQUEST_INSTALL_PACKAGES` + FileProvider + `res/xml/file_paths.xml`）
- Modify: `android/app/build.gradle.kts`（buildFeatures buildConfig=true；versionCode 4 / versionName 0.3.0）
- Modify: `android/app/src/main/java/com/cyz/wxyd/MainActivity.kt`（JS 桥转发）

**Interfaces:**
- Consumes: Task 3 check/download URL（需拼 START_URL origin）；MainActivity 的 CookieManager 会话（check 需 Cookie：`CookieManager.getInstance().getCookie(base)` 经 HttpURLConnection 请求头）
- Produces: `UpdateManager.check(activity, json: String)`（解析+弹窗+下载+安装）、`UpdateManager.ignore(code: Int)`（SharedPreferences `wxyd_ignored_update`）；JS 桥方法 `getVersionCode(): Int`（BuildConfig.VERSION_CODE）、`checkUpdate(json: String)`→runOnUiThread 调 UpdateManager.check、`ignoreUpdate(code: Int)`→UpdateManager.ignore

- [ ] **Step 1: gradle+manifest**：buildFeatures/buildConfig；versionCode=4 versionName=0.3.0；manifest 加权限与 provider（authorities `${applicationId}.fileprovider`，exported=false，grantUriPermissions=true，meta-data file_paths）；file_paths.xml：`<external-path name="apk" path=""/>` + `<external-files-path name="dl" path="Download/"/>`。编译：`JAVA_HOME=/home/apps/tools/jdk-17.0.21+9 ./gradlew :app:compileDebugKotlin` → SUCCESS
- [ ] **Step 2: UpdateManager.check**：org.json 解析 json（versionCode/versionName/force/downloadUrl/md5）；`getVersionCode() >= versionCode` 返回；非强制且 SharedPreferences 有该 code → 返回；强制：AlertDialog setCancelable(false) + `setOnKeyListener` 拦 KEYCODE_BACK，按钮「立即升级」/「退出应用」(finishAffinity)；非强制：「立即升级」/「稍后」。弹前先检查 `canRequestPackageInstalls()` 无权限则引导设置页。
- [ ] **Step 3: 下载+安装**：DownloadManager（URL=origin+downloadUrl，destination `setDestinationInExternalFilesDir(context, "Download", "wxyd-{v}.apk")`，notification visible）；广播 ACTION_DOWNLOAD_COMPLETE → 查询本地 uri → md5 校验（不符 toast 拒装并删文件）→ FileProvider content uri + `ACTION_VIEW application/vnd.android.package-archive` + FLAG_GRANT_READ_URI_PERMISSION + FLAG_ACTIVITY_NEW_TASK。
- [ ] **Step 4: MainActivity 桥**：现有 `addJavascriptInterface` object 追加三方法。
- [ ] **Step 5: 编译+打正式包**：`./gradlew :app:assembleRelease` → SUCCESS；apksigner verify 签名有效；APK 复制 `/apps/shareFile/apk/`（为 Task 7 冒烟备料——注意此 APK 本身 versionCode=4，上传后即可验证升级链）
- [ ] **Step 6: Commit** `feat(android): 内置升级(强制不可关/DownloadManager/FileProvider 安装/忽略记录)`

### Task 7: 端到端冒烟 + 文档收尾

**Files:**
- Modify: `docs/superpowers/specs/2026-11-10-apk-upgrade-design.md`（检查清单勾选 + 版本段记提交号）

- [ ] **Step 1: 服务端链路**：重启新 jar → PC 上传 0.3.0 APK（force=1）→ check：`curl -b "JSESSIONID=<管理员会话>" "http://localhost:8090/api/app/version/check?code=3"` → body.versionCode=4 force=1；老版本上传被拒冒烟：重传 0.2.1 → 错误提示
- [ ] **Step 2: 安卓真机**：装 versionCode=3 旧包 → 启动 → 冷启动 check 弹强制窗（无取消、返回键无效）→「立即升级」→ 通知栏下载 → md5 校验 → 安装器 → 装完 0.3.0 启动不再弹。非强制包：弹窗「稍后」后冷启动不再弹（SharedPreferences 生效）
- [ ] **Step 3: 检查清单**：spec 检查清单逐项勾选/注记，文档版本段记 commit hash
- [ ] **Step 4: Commit** `docs(apk): 冒烟结果与检查清单收尾`（与 spec 同 commit 原则：本任务提交包含 spec 修订）

---

## Self-Review 记录

- Spec 覆盖：上传解析(1/2)、入库与菜单(2)、check/下载(3)、PC 页(4)、H5 桥(5)、安卓端(6)、清单(7)——全覆盖。
- 类型一致性：`UpdateManager.check(activity, json)`、`ignore(code)`、JS 桥 `checkUpdate/ignoreUpdate/getVersionCode` 各任务引用一致；REST 路径 `app/version/*`、`apk/download/{v}` 一致。
- 无测试框架限制下每任务保留自检/冒烟步骤；Task 1 伪 TDD（main 先行）。
- Review Focus 五项均有对应任务步骤（1→T1S4、2/3→T3S4、4→T5S1/T6S2、5→T5S2/T6S2）。
