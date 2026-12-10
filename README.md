# 小泽助手（wxyd）

基于 Spring Boot 2.7.18 的轻量运维管理平台，前后端一体（桌面版 + H5 + Android 原生 App），单 jar 部署。

核心能力：
- **运维管理基础盘**：用户管理（注册审批/OAuth/邮箱验证码）、留言板、群聊、菜单显隐管理、记忆笔记、钉钉机器人推送、在线 SQL 工具、Java 8 API 交互式学习
- **AI 模型网关**：`/api/anthropic/**` 与 `/api/openai/**` 双协议入口，上游聚合 WorkBuddy 桌面 App 登录态、Qoder、TRAE 企业版，多账号池轮换 + 跨 provider 择优 + 用量统计
- **金融日报**：SM2 加签 + SM4 加密的外部推送协议、多渠道订阅推送（钉钉/邮件）、内置智能体定时生成日报直写数据库
- **薄荷账**：好友粒度可见性的记账/账单/统计模块（H5 + Android）
- **巡检自动化**：雷达订阅、巡检日报、批次任务（定时调度）
- **Android 客户端**：Kotlin + Compose 原生 App，WebView 加载 H5 + 原生离线记账，APK 版本管理与扫码下载

## ✨ 功能模块

| 模块 | 说明 |
|------|------|
| 🏠 首页 | 欢迎面板 + 实时时钟 |
| 👤 用户管理 | 注册审批制（超级管理员审批），SM4 加密密码，HTTP Session 鉴权（30 天会话）；GitHub/Gitee OAuth 登录、邮箱验证码注册与忘记密码、滑块验证码 |
| 💬 留言板 | 按用户 ID 鉴权（管理员删任意 / 用户删自己的），最多保留 50 条，昵称显示名回退用户名 |
| 👥 群聊 | 桌面/H5/Android 三端；每用户限建 5 群；模糊搜索群名申请加入；群主审批/踢人/直接拉人；消息支持文字/表情/图片；消息记录存浏览器 localStorage，服务器只做中转（拉取即删，7 天兜底清理）；已读回执（仅发送者可见「已读 N/M」） |
| 🌐 模型网关 | AI 模型统一网关：Anthropic/OpenAI 双协议入站，上游为 WorkBuddy 桌面 App 登录态（纯 Java 解密 auth 文件）、Qoder 与 TRAE 企业版（手动粘贴凭据）；账号池多账号轮换 + 每日签到/积分自动化、同名模型合并目录、免费模型优先、付费回退链；每 Key 用量统计与调用明细；仅管理员可配，详见 `docs/wbgateway-routing.md` |
| 📈 金融日报 | 外部系统经 `/common/dayinfo`（SM2 加签 + SM4）推送日报入库；用户订阅（钉钉/邮件多渠道，8-22 点推送窗口）；免登录分享页 `dayinfo-share.html`；内置智能体定时经模型网关生成日报直写数据库；详见 `docs/dayinfo-api.md` / `docs/dayinfo-push-guide.md` / `docs/dayinfo-agent.md` |
| 💰 薄荷账 | 记账/账单/统计模块（H5 + Android）；账单可导入；好友关系 + 好友粒度账单可见性（隐藏/只读 viewer）；离线记账兜底；详见 `docs/bohe-migration-notes.md` |
| 📝 记忆笔记 | 用户级 Markdown 笔记，md 存 `/apps/shareFile/{用户id}/`；分公共/私有（frontmatter visibility），公共笔记可按标题模糊搜索 |
| 💬 H5 聊天机器人 | H5 工作台与 PC 桌面版右下角小泽悬浮球（可拖动/贴边吸附/位置记忆，眼睛/摇头 SMIL 动画），点击进入多轮对话；对话历史存浏览器 localStorage（按用户隔离，同浏览器双页面共享，新建/删除确认/切换/全屏），上下文随请求携带；后端经内置模型网关非流式回答，注入当前日期并可联网搜索+打开网页读实况（`search_web`/`fetch_page` 工具，`wxyd.chatbot.web-search` 开关，默认开）（Key 配置在 env.properties `wxyd.chatbot.gateway-key`，留空=未配置） |
| 🧩 菜单管理 | 仅管理员；四态配置（全部可见/全部隐藏/白名单可见/黑名单不可见）控制各菜单对普通用户的显隐，桌面菜单与 H5 卡片/tab 同步生效；管理员始终可见全部 |
| 🤖 钉钉机器人 | 每用户独立机器人 CRUD，发送文本/文件消息（文件→zip→base64，>20KB 分块 ≤18KB），文件限制 200KB |
| 🚀 APP 版本管理 | 仅管理员上传 APK（服务端纯 Java AXML 解析 versionCode/versionName）；`/api/apk/latest` 永久直链 + 二维码 `apk/qrcode.png`（登录页/H5 登录卡片挂码，App 内嵌 WebView 自动隐藏）；App 内原生升级检查（DownloadManager + FileProvider 静默装） |
| ☕ Java8-API | 384 个 Java API 文档 + 在线编辑运行测试代码（javax.tools.JavaCompiler + JUnit 4，10 秒超时，安全黑名单） |
| 🗄️ SQL 查询 | 仅超级管理员可见的在线 SQL 工具，直连 wxyd 自有 MySQL 数据源；仅允许 SELECT/SHOW/DESC/EXPLAIN/WITH 单语句，分页查询，支持 CSV/Excel 导出 |
| 📑 证据材料整理 | 上传多个 PDF / 图片 / Word / Excel 或 ZIP / 7z 压缩包，按文件名页码标注合并为单一 A4 竖向带页码 PDF：横向旋转、矢量保真、发票并排、Word 宋体/黑体渲染、标注重叠自动填空洞 |
| 📡 雷达订阅 | 订阅数据源定时扫描（每 5 分钟），命中关键词推送钉钉 |
| 🕵️ 巡检日报 | 资产巡检设置 + 定时巡检（每小时整点）+ 日报推送 |
| 📦 批次任务 | 批量任务定义/预览/执行/日志（定时调度） |
| 🎁 福利专区 | 只读展示 dataScan 抓取的帖子列表/详情（图片经 `/api/welfare-img/**` 登录鉴权映射） |
| 📁 文件共享 / 🐚 Shell脚本 / 🔌 Dubbo调用 / 📦 归档下载 | 辅助工具模块 |
| 🔐 登录日志 | 全量/个人登录记录查询（仅管理员） |
| 🎨 主题 | 7 套主题（含跟随系统），持久化到用户 |
| 📱 H5 / Android | H5 独立移动端页面（底部 3 tab 工作台）；Android 原生 App（Kotlin + Compose）WebView 加载 H5 + 原生薄荷账离线记账，支持应用内升级 |

## 🛠 技术栈

| 层级 | 技术 |
|------|------|
| 语言 / 运行时 | **Java 8**（JDK，非 JRE — Java8-API 模块需 `javax.tools.JavaCompiler`） |
| 框架 | Spring Boot **2.7.18** |
| ORM | MyBatis（mybatis-spring-boot-starter **2.3.2**，`mapUnderscoreToCamelCase`） |
| 数据库 | MySQL 8.0.30 + HikariCP 连接池 |
| 安全 | 国密 SM4（CBC + PKCS7Padding + 随机 IV）加密密码与机器人 SECRET、SM2/SM4 金融日报签名（BouncyCastle） |
| JSON | fastjson2 + fastjson1-compat 混用 |
| HTTP 客户端 | OkHttp 4.9.3 |
| 文档/表格 | PDFBox 2.0.24（证据合并）、Apache POI 3.17（docx/xlsx 解析、Excel 导出）、commons-compress 1.21（ZIP/7z） |
| 前端 | jQuery 3.7.1 + 暗色玻璃拟态（glassmorphism）主题（多主题可切换） |
| Android | Kotlin 2.0 + Jetpack Compose（Material3），OkHttp 4.12，详见 `android/README.md` |
| 构建 | Maven 3.8.x |
| 部署 | 单 jar；Docker（eclipse-temurin:8-jre，`-Xmx384m` 适配小内存） |

## 🚀 快速开始

### 前置条件

- **JDK 8**（必须 JDK，非 JRE）
- **Maven 3.8+**
- **MySQL 8.0+**

### 1. 克隆 & 配置

```bash
git clone <repo-url> wxyd
cd wxyd
```

复制环境配置模板并填入真实值：

```bash
cp app/src/main/resources/env.properties.example app/src/main/resources/env.properties
```

`env.properties` 内容（**已 gitignore，永不提交**），按需填写：

```properties
# ── 必填：数据源 ────────────────────────────────
datasource.url=jdbc:mysql://<host>:<port>/<db>?useSSL=false&characterEncoding=utf8&serverTimezone=Asia/Shanghai
datasource.username=<db_user>
datasource.password=<db_password>

# ── 必填：国密 SM4 密钥（16 字节 / 32 位 hex）── 加密用户密码与机器人 SECRET
# 生成方式：运行 com.cyz.util.SMUtil.generateSM4Key()
wxyd.sm4.key=<32_hex_chars>

# ── 必填：超级管理员初始账号（首次启动且 users 表为空时自动播种）──
wxyd.admin.username=admin
wxyd.admin.password=<initial_admin_password>

# ── 可选：GitHub / Gitee OAuth 登录（三项都填才启用）──
wxyd.github.client-id= / client-secret= / redirect-uri= / proxy-host / proxy-port
wxyd.gitee.client-id= / client-secret= / redirect-uri=

# ── 可选：SMTP 邮箱（邮箱验证码注册 / 忘记密码）──
wxyd.smtp.host= / port= / username= / password= / from=

# ── 可选：金融日报推送（SM2 私钥 + 与推送方共用的 SM4 密钥）──
wxyd.dayinfo.sm2-private-key= / sm4-key= / base-url= / notify-window-*
wxyd.dayinfo.agent.enabled= / gateway-key= / model= / cron= / search-days=

# ── 可选：模型网关上游 WorkBuddy 探测（Key 在页面「模型网关」创建，无需在此配置）──
wxyd.wbgateway.workbuddy-exe= / pool-scan-dir= / default-model= / usage-retention-days= / client-version=
```

模板内每项都有详细注释说明取值方式。

### 2. 初始化数据库

```bash
# 基础表
mysql -u root -p < wxyd.sql

# 迁移脚本（按序号 V2 → V34 逐个执行）
for f in app/src/main/resources/sql/V*.sql; do mysql -u root -p < "$f"; done
```

> V 序号不连续是正常的（部分合并进了基础脚本）；全部按序号顺序执行即可覆盖到最新表结构。

### 3. 构建 & 运行

```bash
# 构建（JDK 8）
mvn -pl app -am clean package -DskipTests

# 运行（mock 模式下 tbphx.do 返回 mock 数据）
java -Dwxyd.mock.enabled=true -jar app/target/app-1.0.0.jar
```

打开浏览器访问 **http://localhost:8090/api/login.html**

> **Mock 模式**：`-Dwxyd.mock.enabled=true` 时，外部 `tbphx.do` 网关返回 mock 数据，不影响新增的管理端点（用户/机器人/留言/javaapi 走真实逻辑）。生产环境设为 `false`。

## 📂 项目结构

```
wxyd/
├── app/                              # 唯一可执行模块（单 jar 部署）
│   ├── src/main/java/com/cyz/
│   │   ├── WxydApplication.java      # 启动入口（@PropertySource env.properties）
│   │   ├── config/                   # AuthInterceptor(Session 鉴权), InterceptorConfig,
│   │   │                             #   DataSourceConfig, DataInitializer(播种超管), Sm4KeyHolder
│   │   ├── controller/               # Auth/User/Message/Group/Robot/Menu/SqlQuery/WbGatewayManage/
│   │   │                             #   WbAnthropic/WbOpenAi/DayInfo/AppVersion/ApkDownload/OAuth/
│   │   │                             #   Captcha/LoginLog/Welfare/ApiController(tbphx.do) 等
│   │   ├── service/                  # Auth/User/Message/Group/Robot/Menu/SqlQuery/WbGatewayKey/
│   │   │                             #   DayInfo/LoginLog 等业务实现
│   │   ├── mapper + resources/mapper/*.xml   # MyBatis Mapper（MysqlMapper/WbGatewayMapper/NoteIndexMapper/RadarMapper 等）
│   │   ├── wbgateway/                # AI 模型网关（近期开发重点）
│   │   │   ├── WbAnthropicSseWriter / WbOpenAiSseWriter   # 双协议 SSE 输出
│   │   │   ├── WbGatewayChatService  # 执行核心：候选链 + 用量记录
│   │   │   ├── pool/                 # 账号池（自动发现、at-rest 密钥、积分自动化签到）
│   │   │   ├── provider/             # ProviderRegistry 适配器 + CompositeCatalog 合并 + FreePriority
│   │   │   ├── qoder/                # Qoder 客户端 / 每日签到 Job
│   │   │   └── trae/                 # TRAE 客户端 / SOLO 协议
│   │   ├── dayinfo/agent/            # 金融日报内置智能体（工具调用循环经内置网关生成并直写数据库）
│   │   ├── bohe/                     # 薄荷账（controller/mapper/model/service）
│   │   ├── apk/                      # APK AXML 解析器（versionCode/versionName）
│   │   ├── radar/ / patrol/ / batch/ # 雷达订阅 / 巡检日报 / 批次任务（各含 controller/model/service，调度共用 pool-size=2 调度器）
│   │   ├── pdf/                      # PdfMergeService + PdfMergeController（证据材料整理，PDFBox 2.0.24）
│   │   ├── javaapi/                  # Java8 API 学习平台（model/service/controller 子包）
│   │   ├── note/                     # 用户级 Markdown 记忆笔记（controller/service）
│   │   ├── push/                     # PushService（钉钉文件→zip→base64 分块推送）
│   │   ├── filter/                   # RepeatReadFilter（multipart 免包装）、DoSuffixFilter
│   │   ├── mock/                     # MockAspect（mock 模式兜底 tbphx.do）
│   │   └── aspect/                   # ControllerAspect（traceId/clientIp MDC，实现 CommController 的业务控制器统一环绕）
│   ├── src/main/resources/
│   │   ├── application.yml           # port 8090, context-path /api, session 30d
│   │   ├── env.properties(.example)  # 环境配置（真实文件 gitignore）
│   │   ├── data/                     # 384 个 Java API 文档（Markdown）
│   │   ├── mapper/*.xml              # MyBatis SQL
│   │   ├── sql/V2..V34__*.sql        # 迁移脚本（按序号执行）
│   │   └── static/                   # 前端页面 + CSS + JS
│   │       ├── login.html / register.html / forgot.html   # 登录/注册/忘记密码
│   │       ├── index.html            # 管理后台（桌面版单页）
│   │       ├── h5.html               # 移动端单页（底部 3 tab 工作台）
│   │       ├── dayinfo-share.html    # 日报免登录分享页
│   │       ├── manifest.json / sw.js # PWA
│   │       └── Assets/js/            # gateway.js(网关) / dayinfo.js / h5-bohe.js(薄荷账) /
│   │                                 #   appversion.js(版本管理) / patrol.js / batchtask.js / welfare.js 等
│   └── pom.xml                       # Lombok 显式 1.18.30（JDK 16+ 构建机兼容）
├── android/                          # Android 原生客户端（Kotlin + Compose，独立构建，见 android/README.md）
├── docs/                             # 模块设计文档（唯一权威说明，见下方「文档」）
├── wxyd.sql                          # 基础数据库建表脚本
└── pom.xml                           # 父 POM（Spring Boot 2.7.18，唯一模块 app）
```

## 📚 模块设计文档

以下模块有对应设计文档，作为该模块的**唯一权威说明**（改动代码前必读、改完必同步、与代码同一 commit 提交）：

| 模块 | 文档 |
|------|------|
| `wbgateway` 模型网关（路由/provider/账号池/协议转换） | `docs/wbgateway-routing.md` |
| `dayinfo` 金融日报（推送协议/订阅/内置智能体） | `docs/dayinfo-api.md`、`docs/dayinfo-push-guide.md`、`docs/dayinfo-agent.md` |
| `bohe` 薄荷账迁移与表结构 | `docs/bohe-migration-notes.md` |

## 🔌 API 接口

Context-path：`/api`，所有路径前缀 `/api/`。除登录/注册外均需 Session 鉴权（未登录返回 401）。统一响应 `com.cyz.pojo.Result`：`{errorCode, errorMsg, traceId, clientIp, body}`，成功 `errorCode === "000000"`。

### 认证

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `register` | 注册（待审批），SM4 加密密码 |
| POST | `login` | 登录，创建 HTTP Session（30 天） |
| POST | `logout` | 注销，销毁 Session |
| GET | `oauth/github` → `oauth/github/callback` | GitHub OAuth 登录（需 env 配置，未配置即禁用） |
| GET | `oauth/gitee` → `oauth/gitee/callback` | Gitee OAuth 登录 |
| GET/POST | `captcha/slider` / `captcha/verify` | 滑块验证码生成/校验 |

### 用户管理

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `user/list` | 用户列表（管理员看全部，普通用户只看自己） |
| POST | `approveUser` / `rejectUser` / `deleteUser` | 审批/删除（仅管理员） |
| POST | `user/updateDisplayName` | 设置昵称 |
| GET | `user/info` | 当前用户 `username` / `role` / `isAdmin` |

### 留言板

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `queryMessage` / `addMessage` / `delMessage` | 查询 / 新增（保留最新 50 条） / 删除 |

### 钉钉机器人

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `robot/list` / `robot/add` / `robot/update` / `robot/delete` | 机器人 CRUD |
| POST | `robot/send` | 发送消息（text / file，文件 ≤200KB） |

### 模型网关

入站协议端点（Key 鉴权，`x-api-key` / `Bearer`，Key 在「模型网关」页创建）：

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `anthropic/v1/messages` | Anthropic Messages 协议（SSE 流式/非流式） |
| POST | `anthropic/v1/messages/count_tokens` | token 计数 |
| GET | `anthropic/v1/models` | 模型列表 |
| POST | `openai/v1/chat/completions` | OpenAI Chat Completions 协议（入站先转内部 Anthropic 形态，共用同一管线） |
| GET | `openai/v1/models` | 模型列表 |

管理端点（仅管理员，Session 鉴权）：`gateway/keys*`（Key CRUD/启停/ reveal/默认模型）、`gateway/models`、`gateway/status`、`gateway/admin/pool/*`（账号池启停/移除）、`gateway/admin/usage/*`（用量汇总/明细）、`gateway/admin/free-priority`、`gateway/admin/fallback-models`、`gateway/admin/priority-providers`、`gateway/admin/automation/*`（签到/积分自动化）、`gateway/admin/browser-login/*`（WorkBuddy 扫码登录）。

> 路由机制、候选链、账号池冷却等设计细节见 `docs/wbgateway-routing.md`。

### 金融日报

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `common/dayinfo` | 外部推送入口（SM2 加签 + SM4，见 `docs/dayinfo-push-guide.md`） |
| GET | `dayinfo/list` / `latest` / `detail` | 日报分页/最新/详情（登录可用） |
| GET | `wdayinfo/detail` | 免登录分享详情（分享 token） |
| GET/POST | `dayinfo/subscribe/*` | 我的订阅 / 添加 / 删除 / 启停 / 测试推送 |
| POST/GET | `dayinfo/agent/run` / `agent/status` | 手动触发 / 状态查询（内置智能体） |

### 薄荷账

| 方法 | 路径 | 说明 |
|------|------|------|
| GET/POST | `bohe/bill/list` / `save` / `delete` | 账单查询 / 保存 / 删除 |
| GET | `bohe/stats` | 统计 |
| GET/POST | `bohe/friend/*` | 好友列表 / 申请 / 同意 / 删除 / 隐藏账单 |
| GET | `bohe/user/search` | 用户搜索（加好友） |
| GET/POST | `bohe/visibility` | 好友粒度可见性 |
| POST | `bohe/import` | 账单导入 |

### APP 版本管理

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `app/version/upload` | 上传 APK（仅管理员，服务端 AXML 解析版本号） |
| GET | `app/version/check` | 版本检查（App 内升级） |
| GET | `app/version/list` / `delete` | 列表 / 删除（仅管理员） |
| GET | `apk/latest` | 最新版永久下载直链 |
| GET | `apk/qrcode.png` | 下载二维码（登录页挂码） |
| GET | `apk/download/{versionName}` | 指定版本下载（支持 Range 断点续传） |

### Java8 API 学习

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `javaapi/classes` | API 列表（384 个，按字母排序） |
| GET | `javaapi/classes/{name}` | API 详情（方法 + 测试用例） |
| POST | `javaapi/classes/{name}/test` | 编译执行测试代码 |
| POST | `javaapi/classes/reload` | 重新加载 API 数据 |

### 群聊

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `group/my` | 我加入的群列表 |
| POST | `group/create` | 创建群聊（每人最多 5 个） |
| GET | `group/search?keyword=` | 群名模糊搜索 |
| POST | `group/apply` / `group/handle` | 申请入群 / 审批 |
| POST | `group/invite` / `group/kick` | 拉人 / 踢人（仅群主） |
| GET | `group/members?groupId=` | 成员列表 |
| POST | `group/img` | 上传聊天图片（≤5MB） |
| POST | `group/send` | 发消息（text/emoji/image），返回 msgId |
| GET | `group/pull` | 拉取中转消息（拉走即删，同时记为已读） |
| GET | `group/reads?groupId=` / `group/readers?msgId=` | 已读计数 / 已读人明细（仅发送者） |

### 记忆笔记（用户级）

md 文件存于 `{wxyd.share.dir}/{用户id}/{标题}.md`，元数据内嵌 YAML frontmatter（name/category/visibility，缺省 public）。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `note/list` | 我的笔记列表（含预览，按更新时间倒序） |
| GET | `note/search?keyword=` | 按标题模糊搜索公共笔记 |
| GET | `note/get?ownerId=&name=` | 读单篇（自己的任意 / 他人的公共笔记） |
| POST | `note/save` / `note/delete` | 新增/更新/改名 / 删除自己的笔记 |

### 菜单管理（仅管理员）

四态模型：`visible=1 且无名单` 全部可见；`visible=0 且无名单` 全部隐藏；`visible=1 且有名单` 白名单可见；`visible=0 且有名单` 黑名单不可见。管理员始终可见全部；首页/我的固定可见。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `menu/all` / `menu/visible` | 全部菜单及配置 / 当前用户可见菜单 |
| POST | `menu/save` | 保存配置 `{menuKey, visible, userIds}` |

### 雷达订阅 / 巡检日报 / 批次任务

| 方法 | 路径 | 说明 |
|------|------|------|
| GET/POST | `radar/list` / `add` / `delete` / `toggle` / `test` | 雷达订阅 CRUD / 启停 / 测试（每 5 分钟扫描推送） |
| GET/POST | `patrol/status` / `runNow` / `setting` / `testPush` | 巡检状态 / 立即执行 / 设置 / 测试推送（每小时整点） |
| GET/POST | `batch/list` / `save` / `run` / `preview` / `log` | 批次任务 CRUD / 执行 / 预览 / 日志 |

### 文件共享

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `share/list` | 共享文件列表（存于 `wxyd.share.dir`，默认 /apps/shareFile/） |
| POST | `share/upload` / `share/uploadChunk` / `share/merge` | 上传（管理员，支持分片续传） |
| GET | `share/download?name=` | 下载 |
| POST | `share/delete` | 删除（管理员） |

### SQL 查询（仅超级管理员）

直连 wxyd 自有 MySQL 数据源（`mysqlDataSource`），**仅 `role=0` 超级管理员**可用；`/sql/**` 同时受 `AuthInterceptor` 登录拦截。语句经校验仅允许 `SELECT` / `SHOW` / `DESC` / `DESCRIBE` / `EXPLAIN` / `WITH` 单语句，禁止多语句拼接。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `sql/tables` | 列出当前库所有表名 |
| POST | `sql/query` | 执行查询，body：`{"sql":"...","page":1,"size":20}` |
| GET | `sql/export?type=csv\|xlsx&sql=...` | 导出（CSV 带 UTF-8 BOM / Excel SXSSF） |

### 证据材料整理

上传多个 PDF / 图片 / Word / Excel 或 ZIP / 7z 压缩包（可多级嵌套，服务端解压展开），合并为**与离线验证过的 v5 输出逐像素一致**的单一 A4 竖向带页码 PDF。仅登录可见，菜单管理可配显隐。核心规则（v5）：

- **页码标注解析**：文件名「页码：X-Y」/「页码：X」/「N-M」前缀 → 父文件夹「页码：X」兜底；无标注按顺序补齐。
- **冲突空洞分配**：标注重叠的条目按实际页数填入第一个空闲页码空洞，无需硬编码。
- **PDF 页矢量嵌入**（`LayerUtility.importPageAsForm`，不栅格化、文字可选中）；横向页旋转 90°；发票类自动左右并排压缩。
- **xlsx**：备注 + 截图逐条一页，剩余截图两两并排；**docx**：宋体/黑体渲染、考勤类 4 列网格。
- **页脚**：`HELVETICA 11pt` 灰色 0.25，底部居中（`FOOTER_Y = A4H - 24`）。

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `pdf/merge` | 多文件合并（≤500 个、≤500MB）。成功返回 `application/pdf` 流；失败返回 JSON `{"errorCode","errorMsg"}`（HTTP 200，前端按 `content-type` 区分） |

> `pdfbox` 固定 **2.0.24**；ZIP/7z 解压依赖 commons-compress 1.21 + xz 1.9；docx/xlsx 依赖 poi-ooxml 3.17。中文字体使用系统 `C:/Windows/Fonts/simsun.ttc` + `simhei.ttf`，服务器需为 Windows 或自带字体。

### 福利专区 / 登录日志

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `welfare/list` / `welfare/detail` | 帖子分页列表 / 详情（只读 dataScan 抓取数据） |
| POST | `loginLog/list` | 登录日志分页（仅管理员） |

### 外部网关（遗留）

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `tbphx.do` | 外部 transData 入口（base64 + URLdecode + 防重放；`wxyd.mock.enabled=true` 时返回 mock） |

## 🗄 数据库

| 表 | 说明 |
|----|------|
| `users` | 用户（id, username, password SM4 可空, display_name, role 0=管理员/1=普通, status 0=正常/1=待审/2=拒绝；OAuth/邮箱注册者无密码） |
| `ding_robot` | 钉钉机器人（user_id, name, access_token SM4, secret SM4） |
| `message` | 留言（user_id, ip, info, time） |
| `group_chat` / `group_member` / `group_join_apply` / `group_msg_transit` / `group_msg` / `group_msg_read` | 群聊全家桶（群/成员/申请/中转/登记/已读，V4/V5） |
| `menu_config` / `menu_item` | 菜单显隐四态配置（V6）/ 菜单项（V13） |
| `users.theme` | 界面主题偏好列（V3 ALTER 追加） |
| `note_index` | 笔记索引（V11；正文存文件系统） |
| `login_log` | 登录日志（V14） |
| `day_info` / `day_info_subscribe` | 金融日报 / 多渠道订阅（V15/V16；brief V17、notified V18） |
| `wb_gateway_key` / `wb_gateway_config` / `wb_gateway_usage` | 网关 Key / 网关配置 / 用量明细（V19-V23、V25/V27/V28/V34） |
| `bohe_bill` / `bohe_friend` | 薄荷账账单 / 好友关系（V29/V30/V32） |
| `app_version` | APK 版本（V33） |
| `radar_subscribe` / `scan_source` / `scan_post` / `scan_crawl_log` | 雷达订阅 / dataScan 抓取（V12） |
| `patrol_asset` / `patrol_setting` | 巡检资产 / 巡检设置（V12） |
| `batch_task` | 批次任务（V24） |
| `operinfo` / `action` / `requestlog` / `doc` / `documentFile` / `client` / `socketMessages` | 遗留业务表 |

## 🔒 安全

- **密码加密**：SM4 CBC + 随机 IV（非确定性），登录时解密比对；OAuth/邮箱注册用户密码可空
- **机器人 SECRET**：SM4 加密存储；**网关 Key**：at-rest 加密 + reveal 二次确认
- **鉴权**：HTTP Session + AuthInterceptor（30 天会话，httpOnly cookie）
- **代码沙箱**：Java8-API 执行黑名单（禁止 File/网络/反射/进程/SQL），10 秒超时
- **SQL 查询工具**：仅 `role=0` 超级管理员；语句白名单仅允许只读查询
- **金融日报**：SM2 加签 + SM4 防篡改；**模型网关**：Key 鉴权、管理员端点独立校验
- **密钥**：`env.properties` 已 gitignore，永不提交；SM4/SM2 密钥由 `SMUtil` 生成

## 📝 备注

- 运行时必须使用 JDK（非 JRE）：Java8-API 模块的 `javax.tools.JavaCompiler` 需要 JDK 的 `tools.jar`
- 从 fat jar 运行时，`CodeExecutionService` 自动从 `BOOT-INF/lib/` 提取 JUnit/Hamcrest jar 到临时文件，解决嵌套 jar classpath 不可达问题
- `tbphx.do` 外部网关保留供遗留系统集成，前端已改为直接调用各管理端点
- 调度任务（雷达/巡检/批次/日报/签到等）共用 pool-size=2 的调度器
- Android 客户端独立构建（JDK 17 + Android SDK），见 `android/README.md`；APK 发版必须递增 versionCode，打包后在 PC「版本管理」页上传
