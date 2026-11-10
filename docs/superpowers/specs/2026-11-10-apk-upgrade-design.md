# APK 升级功能设计（服务端版本管理 + 安卓内置升级检查）

日期：2026-11-10　作者：Claude（与 chenzhen 讨论确定）

## 意图与背景

安卓 App 是纯 WebView 壳，更新依赖用户手动卸载重装。本功能提供完整的 OTA 升级链路：
管理员在 PC 端上传 APK → 服务端解析版本号并管理版本 → 安卓端启动/请求时检查 → 弹窗提示
（强制/非强制）→ 确认后原生下载并触发安装。

## 目标 / 非目标 / 反目标

**目标**
- PC 管理员页「版本控制」：上传 APK（自动解析 versionCode/versionName）、强制/非强制开关、备注、列表、删除。
- APK 落盘 `/apps/shareFile/apk/{versionName}/xxx.apk`（用户指定，同版本覆盖）。
- 安卓端：冷启动 + 每次接口请求响应后检查版本；强制升级弹窗不可关闭、不升级退出 App；非强制可忽略。
- 下载走原生 DownloadManager（系统通知栏进度），完成后 FileProvider 触发安装器。

**非目标**
- 不做灰度/指定用户升级、不做增量更新、不做 iOS。
- 纯浏览器打开 H5（非 App 环境）只显示提示条，不提供下载安装。

**反目标**
- 不允许把 APK 解析失败 / 版本号倒退的包发布出去（版本号必须严格递增才生效）。
- 同 versionCode 覆盖仅限「当前最新版本」（修 bug 重发同一版本）；历史版本一律不可覆盖。
- 强制升级期间不允许 H5 继续发业务请求（拦截在 api() 入口，避免半死不活状态）。

## 方案（讨论确定的取舍）

1. **版本号来源**：解析上传的 APK 二进制（AndroidManifest.xml AXML 格式，纯 Java ~100 行解析器，
   无外部依赖）读出真实 versionCode/versionName —— 用户选定方案 A，拒绝服务端自增（与包内容可能不符）。
2. **检查触发点**（2026-11-10 与 chenzhen 复议后确定）：纯原生——`onCreate` 冷启动 + `onResume` 回前台各查一次。
   不做 H5 ajaxSuccess 轮询与 JS 桥转发（页面切换/离线兜底会漏检，原生检查时机覆盖所有使用场景）。
3. **下载安装**：原生 DownloadManager + FileProvider。不用 JS base64 桥（大文件爆内存）。
4. **强制升级交互**：原生 AlertDialog 无取消按钮、返回键无效；取消 = `finishAffinity()` 退出。
   非强制对话框可忽略，勾选「本版本不再提示」记 localStorage。

## 服务端设计

## 表 `app_version` 与迁移脚本编号

迁移脚本为 **V33__app_version.sql**（V32 已被 bohe_friend_hide 占用）：建表 + menu_item 种子 INSERT
（存量库直接执行 V33 即可，DataInitializer 仅服务全新库）。

```sql
CREATE TABLE IF NOT EXISTS `app_version` (
  `id` BIGINT PRIMARY KEY AUTO_INCREMENT,
  `version_code` INT NOT NULL COMMENT 'APK 内 versionCode',
  `version_name` VARCHAR(32) NOT NULL COMMENT 'APK 内 versionName',
  `force` TINYINT NOT NULL DEFAULT 0 COMMENT '1=强制升级',
  `apk_path` VARCHAR(255) NOT NULL COMMENT '/apps/shareFile/apk/{versionName}/xxx.apk',
  `file_size` BIGINT NOT NULL,
  `md5` CHAR(32) NOT NULL,
  `remark` VARCHAR(255) DEFAULT '',
  `create_time` DATETIME DEFAULT CURRENT_TIMESTAMP,
  `create_user` VARCHAR(64),
  UNIQUE KEY `uk_code` (`version_code`)
);
```

### 接口（AppVersionController，`/api/app/**`）

| 接口 | 权限 | 说明 |
|------|------|------|
| POST `app/version/upload` | 超管 | multipart: file + force + remark；解析 APK → 校验 code > 当前最大，或 code == 当前最大（仅最新版可覆盖）→ 存盘入库 |
| GET `app/version/list` | 管理员 | 版本列表倒序 |
| DELETE `app/version/{id}` | 超管 | 删除记录 + 落盘文件 |
| GET `app/version/check?code=N` | 登录 | 返回最新版本 {versionCode, versionName, force, downloadUrl, md5}；N >= 最新则 code=000000 body=null |
| GET `apk/download/{versionName}` | 免登录 | 支持 HTTP Range/206（从头实现，ShareFileController 无现成模式），供 DownloadManager 断点续传；文件名 `wxyd-{versionName}.apk` |

**鉴权注册（关键，AuthInterceptor 是按路径白名单 opt-in，无全局鉴权）：**
- `WebMvcConfig` 新增 pattern `/app/**`（覆盖 /api/app/version/**）。
- **不得**添加 `/apk/**` —— 下载必须保持匿名（DownloadManager 不带 WebView Cookie）。
- 下发给 DownloadManager 的 URL 必须含 context-path `/api`（如 `https://host/api/apk/download/0.2.1`）。

**其他实现要点（builder check 结论）：**
- 菜单 adminOnly 只有管理员一级；超管校验（upload/delete）在服务端做，参照 ShareFileController.isAdmin。
- 下载接口 versionName 路径段做路径穿越防护（照抄 ShareFileController.resolve：拒绝 / \ .. + canonical-path 校验）。
- multipart 上限 2000MB（application.yml 已有），无需调整。
- 安装 intent 需加 FLAG_GRANT_READ_URI_PERMISSION。

目录约定：`wxyd.apk.dir`（默认 `${wxyd.share.dir}/apk`）。

### APK 解析器 `ApkMetaParser`（wxyd.apk 包）

zip 条目 `AndroidManifest.xml` → AXML 二进制解析 versionCode/versionName。
解析失败抛业务异常 → 上传接口返回错误，不入库。

## 安卓端（UpdateChecker.kt，原生自查）

- `AndroidManifest.xml`：新增 `REQUEST_INSTALL_PACKAGES` 权限、`FileProvider` 声明 + `file_paths.xml`。
- `UpdateChecker.kt`（新文件，与 MainActivity 同包）：
  - 触发点：`onCreate` 冷启动 + `onResume` 回前台（2026-11-10 确定放弃 H5 ajaxSuccess 轮询）。
  - 用 `CookieManager.getInstance().getCookie(START_URL)` 取 JSESSIONID（与 WebView 同一登录态），
    调 `app/version/check?code={BuildConfig.VERSION_CODE}`；未登录/请求失败静默跳过（下次触发再查）。
  - 收到响应：比对后弹 AlertDialog；强制 = setCancelable(false) + OnKeyListener 拦返回键，
    「立即升级」→ DownloadManager 下载（md5 校验）→ 安装；按返回键 = finishAffinity() 退出。
  - 非强制：「稍后」关闭；「立即升级」同样下载安装。「本版本不再提示」记**原生 SharedPreferences**
    （key = 被忽略的 versionCode，原生直接写入；onResume 检查前先查该 key，已忽略的版本不弹）。
- 下载完成后（DownloadManager 广播）→ FileProvider `content://` + `ACTION_VIEW` 安装。
- `BuildConfig` 需 buildFeatures { buildConfig = true }（AGP 8 默认关闭）。

## H5 端

- 不改。升级检查全在原生层；纯浏览器打开 H5 不做升级提示（非 App 环境无安装语义）。

## PC 端（index.html + index.js，desktop 平台）

- 新页面 `#/appVersion`，注册 `menu_item` {appVersion, desktop, 版本控制, 📦, #/appVersion, 141, adminOnly=1}。
  存量库走 V32 里的 INSERT。
- 页面元素：上传卡片（file input .apk + 强制开关 checkbox + 备注输入 + 上传按钮，上传中显示
  解析出的版本号回显）、版本列表表格（版本/大小/时间/强制/备注/删除按钮）。
- 风格沿用 shareFile 页（桌面端已有卡片+表格模式）。

## 检查清单

- [x] V33 SQL（表 + menu_item 种子）按序号执行（部署实例日志无表缺失错误）
- [x] ApkMetaParser 对当前 release APK 解析出 3 / 0.2.1（提交 7b09d49）
- [ ] 上传后 `/apps/shareFile/apk/{versionName}/` 存在且下载接口可拉回相同 md5 —— **待用户操作**：
      旧 jar（AS force 别名 bug，提交 ba99d7d 引入、975907c 修复）时期上传失败未入库，
      需在新 jar 上用 PC「版本控制」页重新上传后验证
- [ ] 安卓冷启动 + onResume check → 弹窗（非强制）；强制包弹窗无取消、退出可用；「不再提示」后 onResume 不再弹 —— 待真机冒烟
- [ ] 下载安装链路真机可用（未知来源权限授予）—— 待真机冒烟
- [ ] 同 code 仅最新版可覆盖、老版本 code 上传被拒、更小 code 上传被拒 —— 待重新上传后验证
- [ ] PC 列表/删除正常，非超管看不到「版本控制」菜单
- [x] 文档：本文档随代码一并提交，末尾版本号更新

## 版本

- 代码版本：V4.0 分支，服务端 ba99d7d/7b09d49/975907c/d58c231，安卓端 5f63104（UpdateChecker）
- 遗留：PC 重新上传 APK + 安卓真机冒烟（用例见 docs/superpowers/plans/2026-11-10-apk-upgrade.md Task 2 Step 7 / Task 3）
