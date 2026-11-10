# APK 升级功能 Implementation Plan（剩余部分：PC 管理页 + 安卓原生检查）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 完成升级链路的剩余两端——PC「版本控制」页（上传/列表/删除）与安卓原生升级检查（onCreate+onResume，强制/非强制弹窗，DownloadManager 下载 + FileProvider 安装）。

**Architecture:** 服务端已全部就绪（V33 表、AppVersionController upload/list/check/delete、ApkDownloadController 匿名 Range 下载，提交 ba99d7d/7b09d49）。检查触发为**纯原生**：MainActivity.onCreate + onResume 用 CookieManager 会话调 `/api/app/version/check`；弹窗/下载/安装全在原生 UpdateChecker.kt。**不做 H5 改动、不做 JS 桥**（2026-11-10 与 chenzhen 复议确定，spec 已同步）。

**Tech Stack:** Spring Boot 2.7 / Java 8（服务端已完）；jQuery 3.7.1（PC 页）；Kotlin + DownloadManager + FileProvider（Android，minSdk 26 / targetSdk 34，编译需 JDK 17：`JAVA_HOME=/home/apps/tools/jdk-17.0.21+9 ./gradlew ...`）。

**Spec:** `docs/superpowers/specs/2026-11-10-apk-upgrade-design.md`

## Global Constraints

- 仓库无测试框架（`app/src/test` 不存在）：PC 页用 curl 接口冒烟 + 手工验证；安卓用 `./gradlew :app:compileDebugKotlin` / `assembleRelease` + 真机冒烟。
- 统一响应 `com.cyz.pojo.Result`：`errorCode "000000"`=成功；PC 页 JS 判断 `res.errorCode !== "000000"`。
- check 响应 body 字段：`{versionCode, versionName, force, downloadUrl, md5, remark, fileSize}`；`downloadUrl="/api/apk/download/{versionName}"` 为相对路径，客户端拼 origin（`https://wxyd.us.ci`）。
- 上传 REST：POST `app/version/upload`（multipart: file, force, remark）；列表 GET `app/version/list`（body 为 AppVersion 数组，字段 id/versionCode/versionName/forceFlag/apkPath/fileSize/md5/remark/createTime/createUser）；删除 POST `app/version/delete`（body `{body:{id}}`，Result 包装）。
- PC 页菜单已注册（V33 + DataInitializer，`#/appVersion`，adminOnly）；页面 id 必须是 `appVersion`（index.js hash 路由按 id 找 module-box）。
- JS 改动同步升 `?v=` 版本号（api.html 的 appversion.js 引用、index.js 若改则 index.js?v=N+1）。
- 安卓 check 请求必须带 Cookie（`CookieManager.getInstance().getCookie(START_URL)` 经 HttpURLConnection 请求头）；未登录（401）静默跳过。
- 强制升级弹窗：setCancelable(false) + setOnKeyListener 拦 KEYCODE_BACK；用户按返回 = finishAffinity() 退出。
- 下载：DownloadManager 匿名 URL（origin+downloadUrl），完成后 ACTION_DOWNLOAD_COMPLETE 广播 → MD5 校验 → FileProvider content:// + ACTION_VIEW 安装。
- 「本版本不再提示」：原生 SharedPreferences（`wxyd_ignored_update`，key=versionCode），原生直接写入（无 JS 桥）；onResume 检查前先查。
- `BuildConfig` 需 buildFeatures { buildConfig = true }（AGP 8 默认关闭）。
- 版本号递增：本次发 versionCode=4 / versionName="0.3.0"。
- spec 与代码同一 commit 原则：最后任务包含 spec 检查清单收尾。

## Review Focus

1. **onResume 重复弹窗**：非强制「稍后」关闭后，每次回前台都会重新弹（设计如此，不记「稍后」）；但勾「不再提示」后任何触发点都不再弹 → Task 2 Step 5 真机用例。
2. **弹窗时 Activity 状态**：check 异步回调时 Activity 可能已 destroy，必须 `activity.isFinishing` 防御，避免 BadTokenException → Task 2 Step 3。
3. **下载 URL 凭据**：DownloadManager 无 WebView Cookie，走匿名接口（服务端已保证 /apk/download/** 不在拦截范围）；URL 必须拼 origin，不能只发相对路径 → Task 2 Step 4。
4. **MD5 不符拒装**：下载完成 md5 与 check 返回不一致时 toast 并删文件，绝不拉起安装器 → Task 2 Step 5。
5. **PC 页 XSS**：remark/versionName 等列表字段全部 escapeHtml（照 sharefile.js）→ Task 1 Step 3 渲染函数。

---

### Task 1: PC「版本控制」页（api.html module-box + appversion.js + index.js 懒加载）

**Files:**
- Create: `app/src/main/resources/static/Assets/js/appversion.js`
- Modify: `app/src/main/resources/static/api.html`（新 module-box `id="appVersion"`，插在 loginLog 模块之后；底部 script 区加 `appversion.js?v=1`）
- Modify: `app/src/main/resources/static/Assets/js/index.js`（showPage 懒加载分支 + 升版本号引用）

**Interfaces:**
- Consumes: `app/version/upload|list|delete`（已实现的 REST）
- Produces: `window.AppVersion = { init: function() }`（幂等 initialized 标记，首次进入加载列表）

- [ ] **Step 1: api.html 加 module-box**（结构照 shareFile，api.html:529）：

```html
<div class="module-box" id="appVersion">
    <div class="page-title">版本控制 <span class="admin-badge">仅管理员 · 上传 APK 自动解析版本号</span></div>
    <div class="cert-card" id="avUploadCard">
        <div class="cert-card-tit">上传 APK</div>
        <input type="file" id="avFileInput" accept=".apk" style="display:none">
        <div class="cert-btn-group" style="align-items:center;flex-wrap:wrap;gap:10px;">
            <button class="btn-main" id="avPickBtn" type="button">选择 APK 文件</button>
            <span id="avFileName" style="color:rgba(255,255,255,.75);"></span>
        </div>
        <div class="cert-form-row" style="margin-top:12px;display:flex;gap:10px;align-items:center;flex-wrap:wrap;">
            <label style="display:flex;align-items:center;gap:6px;"><input type="radio" name="avForce" value="0" checked> 非强制升级</label>
            <label style="display:flex;align-items:center;gap:6px;"><input type="radio" name="avForce" value="1"> 强制升级（不升级退出 App）</label>
        </div>
        <input type="text" id="avRemark" placeholder="升级说明（可选）" style="margin-top:12px;width:100%;padding:8px;border-radius:8px;background:var(--glass-3);color:var(--text-1);border:1px solid var(--glass-5);">
        <div class="cert-btn-group" style="margin-top:12px;">
            <button class="btn-main" id="avUploadBtn" type="button">开始上传</button>
            <span id="avUploadMsg" style="color:rgba(255,255,255,.75);"></span>
        </div>
    </div>
    <div class="cert-card">
        <div class="cert-card-tit">版本列表 <span id="avCount" class="sql-result-info"></span></div>
        <table class="data-table">
            <thead><tr>
                <th width="12%">版本名</th><th width="8%">Code</th><th width="8%">强制</th>
                <th width="10%">大小</th><th width="14%">MD5</th><th width="26%">说明</th>
                <th width="14%">时间</th><th width="8%">操作</th>
            </tr></thead>
            <tbody id="avTableBody">
                <tr><td colspan="99" style="text-align:center;color:#999;">加载中…</td></tr>
            </tbody>
        </table>
    </div>
</div>
```

- [ ] **Step 2: api.html 底部加脚本引用**：在 sharefile.js 引用（api.html:1223）之后加 `<script src="Assets/js/appversion.js?v=1" type="text/javascript"></script>`。
- [ ] **Step 3: 写 appversion.js**（照 sharefile.js 结构：IIFE 挂 window.AppVersion，escapeHtml/fmtSize/fmtTime 工具函数照抄）：
  - `init()`：`initialized` 幂等；首次调 `loadList()` 并 `bindEvents()`。
  - `loadList()`：GET `app/version/list`，渲染 avTableBody；每行删除按钮 `<button class="btn-del" data-id="...">删除</button>`；强制列 `f.forceFlag==1 ? '<span style="color:#f87171;">强制</span>' : '否'`；MD5 显示前 8 位；删除按钮/所有动态字段均 escapeHtml。
  - 事件（事件委托绑定在 document 或卡片上）：avPickBtn→avFileInput.click；avFileInput change→回显文件名到 avFileName；avUploadBtn→FormData(file=new FormData(), file=文件, force=选中 radio 值, remark=avRemark.value)，`$.ajax({url:"app/version/upload", type:"post", data:fd, processData:false, contentType:false})`；成功（errorCode==="000000"）toast「发布成功 vX.Y.Z」+ 清空选择 + loadList()；失败显示 res.errorMsg；上传期间按钮 disabled。
  - 删除点击：confirm("确认删除该版本？记录与 APK 文件将一并删除") → POST `app/version/delete` `data: JSON.stringify({body:{id}})` `contentType:"application/json"` → 成功 loadList()。
- [ ] **Step 4: index.js 懒加载分支**：在 batchTask 分支（index.js:156 附近）后加：

```javascript
// APK 版本控制模块懒加载（仅管理员）
if (target === "appVersion" && window.AppVersion) {
    AppVersion.init();
}
```

  并把 api.html 里 index.js 的引用 `?v=N` 升为 `?v=N+1`（先 grep 现值）。
- [ ] **Step 5: 语法验证**：`node --check appversion.js && node --check index.js` → 无输出。
- [ ] **Step 6: 手工验证**：`mvn -pl app -am clean package -DskipTests` 后重启 jar，PC 超管登录 → 侧栏「版本控制」→ 上传 `android/app/build/outputs/apk/release/app-release.apk`（非强制）→ 列表出现 0.2.1/3，`ls /apps/shareFile/apk/0.2.1/` 有文件；非管理员登录确认菜单不可见。
- [ ] **Step 7: Commit** `feat(apk): PC 版本控制页(上传/列表/删除)`

### Task 2: 安卓原生升级检查 UpdateChecker.kt + Manifest/Gradle + MainActivity 接线

**Files:**
- Create: `android/app/src/main/java/com/cyz/wxyd/UpdateChecker.kt`
- Create: `android/app/src/main/res/xml/file_paths.xml`
- Modify: `android/app/src/main/AndroidManifest.xml`（REQUEST_INSTALL_PACKAGES 权限 + provider 声明）
- Modify: `android/app/build.gradle.kts`（buildConfig=true；versionCode=4 / versionName="0.3.0"）
- Modify: `android/app/src/main/java/com/cyz/wxyd/MainActivity.kt`（onCreate/onResume 挂 check）

**Interfaces:**
- Consumes: GET `{origin}/api/app/version/check?code={BuildConfig.VERSION_CODE}`（Cookie 鉴权）→ Result JSON `{errorCode, body:{versionCode,versionName,force,downloadUrl,md5,remark,fileSize}}` 或 body=null；GET `{origin}/api/apk/download/{versionName}`（匿名，支持 Range）
- Produces: `object UpdateChecker { fun check(activity: Activity) }`（MainActivity.onCreate/onResume 调用，内部异步全链路：请求→弹窗→下载→安装）

- [ ] **Step 1: gradle + manifest + file_paths.xml**：
  - build.gradle.kts defaultConfig 内 versionCode=3→4、versionName="0.2.1"→"0.3.0"；android 块加 `buildFeatures { buildConfig = true }`。
  - AndroidManifest.xml：`<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />`；application 内：

```xml
<provider
    android:name="androidx.core.content.FileProvider"
    android:authorities="${applicationId}.fileprovider"
    android:exported="false"
    android:grantUriPermissions="true">
    <meta-data android:name="android.support.FILE_PROVIDER_PATHS"
        android:resource="@xml/file_paths" />
</provider>
```

  - file_paths.xml：`<paths><external-files-path name="apk" path="Download/" /></paths>`。
  - 验证：`JAVA_HOME=/home/apps/tools/jdk-17.0.21+9 ./gradlew :app:compileDebugKotlin`（在 android/ 目录）→ SUCCESS。若 androidx.core 未在依赖中，改用 `android.support.v4.content.FileProvider` 或直接加 `implementation("androidx.core:core-ktx:1.12.0")`（先查 app/build.gradle.kts dependencies）。
- [ ] **Step 2: UpdateChecker.kt 骨架 + check 请求**：

```kotlin
object UpdateChecker {
    fun check(activity: Activity)   // 入口，MainActivity 调用
}
```

  - 请求：HttpURLConnection，URL = `"https://wxyd.us.ci"`（取自 MainActivity.START_URL 解析的 origin，const 存 `UpdateChecker` 或复用 START_URL `Uri.parse(START_URL).let { "${it.scheme}://${it.host}" }`）+ `/api/app/version/check?code=${BuildConfig.VERSION_CODE}`；请求头 `Cookie: CookieManager.getInstance().getCookie(START_URL)`；全部在后台线程（`Thread { }.start()` 简单起见，无协程依赖）；HTTP 200 且 errorCode=="000000" 且 body 非空 → 继续，否则静默返回（未登录 401 / 网络失败 / body=null）。
  - 回调主线程前检查 `activity.isFinishing || activity.isDestroyed` → 直接返回。
- [ ] **Step 3: 弹窗逻辑**（org.json 解析 body——android 平台自带）：
  - `BuildConfig.VERSION_CODE >= body.versionCode` → 返回。
  - 非强制且 SharedPreferences（activity.getSharedPreferences("wxyd_ignored_update", MODE_PRIVATE)）有 `ignored_${versionCode}` → 返回。
  - 弹窗前查 `activity.packageManager.canRequestPackageInstalls()`，false → 先跳设置页 `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES`（data=`package:${activity.packageName}`），不弹窗（返回后下次触发再走流程）。
  - 强制：`AlertDialog.Builder(activity).setCancelable(false)` + `setOnKeyListener { _, keyCode, _ -> keyCode == KeyEvent.KEYCODE_BACK }`（吃掉返回键）；`setOnDismissListener` 无——返回键被拦截后唯一出口是按钮。按钮：「立即升级」→ startDownload；「退出应用」→ `activity.finishAffinity()`。布局含 remark（升级说明）与版本名：`发现新版本 v${versionName}${if (remark.isNotEmpty()) "\n\n$remark" else ""}`。
  - 非强制：消息同上；「立即升级」→ startDownload；「稍后」→ dismiss；neutral 按钮「本版本不再提示」→ 写 `ignored_${versionCode}=true` 后 dismiss。
- [ ] **Step 4: 下载 + 安装**：
  - `startDownload(activity, body)`：DownloadManager.Request(Uri.parse(origin + body.downloadUrl))，setTitle("小泽助手 " + versionName)，`setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, "wxyd-${versionName}.apk")`，setNotificationVisibility(VISIBILITY_VISIBLE)，mimeType `application/vnd.android.package-archive`；enqueue 得 downloadId；用 `activity.registerReceiver`（receiverFlags = RECEIVER_NOT_EXPORTED，API 26 上用 ContextCompat.registerReceiver 或 registerReceiver(receiver, filter)）注册 ACTION_DOWNLOAD_COMPLETE。
  - 广播回调：`DownloadManager.Query().setFilterById(downloadId)` 查 `COLUMN_STATUS==STATUS_SUCCESSFUL` 拿本地 `COLUMN_LOCAL_URI`（file:// 路径）；MD5 逐块计算（64K 缓冲）与 body.md5 比较，不符 → Toast「安装包校验失败，已删除」+ File.delete()；相符 → FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f) + `Intent(ACTION_VIEW)` + setDataAndType + `FLAG_GRANT_READ_URI_PERMISSION` + `FLAG_ACTIVITY_NEW_TASK` → startActivity。
  - 下载中重复触发 check：activity 级 `var downloading = false`（object 持有 @Volatile），true 时跳过新弹窗；下载完成/失败复位。
- [ ] **Step 5: MainActivity 接线**：`onCreate` 尾部（loadUrlFresh 之后）与 `onResume` 加 `UpdateChecker.check(this)`；onResume 首次（onCreate 后紧接 onResume）会连查两次——object 内加 `lastCheckAt` 时间戳，5 秒内重复 check 直接跳过。
- [ ] **Step 6: 编译**：`./gradlew :app:compileDebugKotlin` → SUCCESS。
- [ ] **Step 7: 真机冒烟（versionCode=3 旧包已装时）**：`./gradlew :app:assembleRelease` → 打出 0.3.0 包；服务端已上传 0.3.0（force=1）→ 装 versionCode=3 包启动 → 弹强制窗（无取消/返回键无效）→「立即升级」→ 通知栏下载 → md5 校验 → 安装器拉起；装完启动不再弹。再传一个 force=0 的版本验证：弹窗「稍后」onResume 再弹、「不再提示」后不弹。
- [ ] **Step 8: Commit** `feat(android): 原生升级检查(启动/回前台, 强制不可关, DownloadManager+FileProvider 安装, 忽略记录)`

### Task 3: 端到端冒烟 + spec 检查清单收尾

**Files:**
- Modify: `docs/superpowers/specs/2026-11-10-apk-upgrade-design.md`（检查清单勾选/注记 + 版本段记提交号）

- [ ] **Step 1: 服务端链路冒烟**：新 jar 重启后（Task 1 已传 0.3.0）：
  - `curl -s -b "JSESSIONID=<超管会话>" "http://localhost:8090/api/app/version/check?code=3"` → body.versionCode=4。
  - `curl -s -b ... "http://localhost:8090/api/app/version/check?code=4"` → body=null。
  - 老 code 上传被拒：重传 0.2.1 → errorMsg 含「不大于当前最新」。
- [ ] **Step 2: 安卓真机**：Task 2 Step 7 的用例逐项确认；覆盖 Review Focus 1（稍后重复弹/不再提示不弹）、4（md5 不符拒装——可临时改 check 返回 md5 模拟，冒烟后复原）。
- [ ] **Step 3: spec 收尾**：检查清单逐项勾选或注记原因；版本段记最终 commit hash；确认本文档改动与最后一个功能 commit 同批或单独 docs commit。
- [ ] **Step 4: Commit** `docs(apk): 升级链路冒烟结果与检查清单收尾`

---

## Self-Review 记录

- Spec 覆盖：PC 页（Task 1）、安卓检查/弹窗/下载/安装（Task 2）、清单（Task 3）；spec 中 H5 章节（ajaxSuccess/JS 桥）已被 2026-11-10 修订明确移除，无遗留任务。
- 类型一致：`UpdateChecker.check(activity)`、SharedPreferences key `ignored_${versionCode}`、REST 字段名（forceFlag 列表 vs force check）与既有服务端实现逐字核对过。
- Review Focus 五项均有归属任务与用例（1→T2S3/S7、2→T2S2、3→T2S4、4→T2S4/S7、5→T1S3）。
- 服务端三任务（原 Task 1-3：解析器/V33/接口）已随提交 ba99d7d、7b09d49 完成，从本计划移除。
