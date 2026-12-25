# TRAE 个人版接入（双槽位热备 + 浏览器扫码登录）实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在现有 TRAE 企业版通道内新增个人版单账号槽位（独立凭据文件），企业槽不可用时自动落个人槽；个人版通过浏览器扫码登录（回调打回 wxyd 端点）接入。

**Architecture:** `TraeClient` 从单实例状态改为按 `Slot{ENTERPRISE, PERSONAL}` 隔离的双状态（凭据缓存/判死/余额各自独立，凭据文件分 `credential.json` / `credential-personal.json`）；`TraeProvider.open()` 企业槽失败且 kind ∈ 降级集合时换个人槽重跑同一候选链；个人版登录走「生成登录 URL → TRAE 授权页扫码 → 回调端点 state 校验 → 个人版 Exchange」。

**Tech Stack:** Java 8 / Spring Boot 2.7 / OkHttp / JUnit 4（纯单元测试，不起 Spring 上下文）

**Spec:** `docs/superpowers/specs/2026-12-24-trae-personal-design.md`（决策 1-13 全部已定，本计划不重新议）

## Global Constraints

- Java 8 语法（无 var/switch 表达式/文本块）。
- **refresh_token/token 值绝不落日志**（全局约束；回调端点入参日志必须脱敏）。
- 设备指纹（machineId/deviceId）首次生成后**永久固定**；个人槽指纹独立于企业槽；re-login 复用已存指纹。
- 企业版对外行为**零变化**：现有企业路径 diff 最小，`status()` 顶层结构保持兼容（新增 `personal` 子对象）。
- RT 轮换 merge 回写：Exchange 响应带新 RT 才覆盖，否则保留旧的。
- 个人版 Exchange：`POST https://api.trae.com.cn/cloudide/api/v3/trae/oauth/ExchangeToken`，body `{ClientID:"en1oxy7wnw8j9n", ClientSecret:"-", RefreshToken, UserID}`。
- **编译/测试在宿主机执行**（WSL 编译过慢）：所有 `mvn` 验证步骤给出命令即可，由用户在宿主机跑并回报结果；不要在 WSL 里反复跑 `mvn package`（一次 `mvn -pl app -am test` 收尾即可）。
- 文档同步：`docs/wbgateway-routing.md` 第八节与代码同一 commit 更新。

## Review Focus

1. **回调端点无 Session**——浏览器新标签页可能不带 cookie：回调必须靠一次性 state 鉴权，无 state/state 过期/已消费 → 拒绝且不泄露任何 token（测试 Task 3）。
2. **回调 query 含 refreshToken/userJwt**——地址栏可见、会被 ControllerAspect 记录入参日志：回调端点必须脱敏（测试 Task 3 + 代码审查项）。
3. **企业 30021 / 个人 RT 失效误判**——粘贴凭据先企业后个人重试，两次都失败时报错不得混淆两个槽的状态（测试 Task 2）。
4. **个人槽指纹先于凭据落盘**——login/start 生成指纹必须立即写文件，回调凭据 merge 时不得覆盖或重生成指纹（测试 Task 1 + Task 3）。
5. **企业槽行为回归**——status() 顶层字段、open() 企业路径、checkin 企业签到在改动后必须与改动前行为一致（每个任务的测试 + Task 7 整体编译）。

---

### Task 1: TraeCredentialStore 双文件 + 指纹先落盘

**Files:**
- Modify: `app/src/main/java/com/cyz/wbgateway/trae/TraeCredentialStore.java`
- Create: `app/src/test/java/com/cyz/wbgateway/trae/TraeCredentialStoreTest.java`

**Interfaces:**
- Produces: `static Path storePath(String fileName)`（带参重载）、`static void save(String fileName, JSONObject payload)`、`static JSONObject load(String fileName)`——原有无参版本保留并委托 `save("credential.json", …)` / `load("credential.json")`，企业路径调用点零改动。
- Produces: `Credential.slotted(String fileName)` 无需——个人槽文件名常量 `public static final String PERSONAL_FILE = "credential-personal.json"`。

- [ ] **Step 1: 写失败测试**（JUnit4，`user.dir` 指向 JUnit 临时目录可用 `@Before` 里 `System.setProperty("user.dir", tempDir)`；静态方法直接可测）

```java
// 断言三点：
// 1. storePath("credential-personal.json").getFileName() 以 credential-personal.json 结尾；
//    storePath()（无参）以 credential.json 结尾。
// 2. save(PERSONAL_FILE, 只有 machineId/deviceId 的 payload) 后 load(PERSONAL_FILE) 返回
//    非空 payload，access_token 为空串，machineId 是 64 hex、deviceId 匹配 ^[1-9]\d{14}$。
// 3. save(PERSONAL_FILE, 带 machineId/deviceId + access_token 的 payload) 覆盖后指纹不变
//    （merge 语义：save 不生成、不覆盖已存在的 machineId/deviceId）。
```

- [ ] **Step 2: 跑测试确认失败**（宿主机）：`mvn -pl app test -Dtest=TraeCredentialStoreTest` → 编译失败（方法不存在）
- [ ] **Step 3: 实现**：`storePath(String fileName)` = `Paths.get(user.dir, "data", "trae", fileName)`；`save/load` 加 fileName 重载，原单参逻辑参数化；`save` 里 `isBlank(machineId)` 才生成（现有行为已是 merge，只需确认不覆盖）。
- [ ] **Step 4: 跑测试确认通过**（同 Step 2 命令）→ PASS
- [ ] **Step 5: Commit** `feat(trae): 凭据存储支持双槽位文件`

### Task 2: TraeClient 双槽位状态 + 个人版 Exchange

**Files:**
- Modify: `app/src/main/java/com/cyz/wbgateway/trae/TraeClient.java`
- Create: `app/src/test/java/com/cyz/wbgateway/trae/TraeClientSlotTest.java`

**Interfaces:**
- Produces: `public enum Slot { ENTERPRISE, PERSONAL }`（TraeClient 内部嵌套）
- Produces: `public synchronized Credential credential(Slot slot)`、`public synchronized void forceRefresh(Slot slot)`、`public synchronized boolean refreshTokenDead(Slot slot)`、`public synchronized String lastRefreshError(Slot slot)`、`public synchronized Credential exchangePersonalInput(String input)`（粘贴降级入口：先企业 Exchange，30021/RT 失效类错误 → 个人版 Exchange，成功记入 PERSONAL 槽 + GetUserInfo 补 uid/nickname/phone/email）
- Produces: `private Credential exchangePersonal(String rt, String uid, String nickname)`——个人版 Exchange（OAUTH_HOST + CLIENT_ID body），响应信封 `{code:0, Result|Data:{...}}` 兼容（复用 `resultOf`）
- Produces: `private Credential getUserInfo(Credential c)`——`POST {OAUTH_HOST}/cloudide/api/v3/trae/GetUserInfo`，body `{ReqSource:"IDE", IDEVersion:IDE_VERSION}`，头 `X-Cloudide-Token: <accessToken>` + `traeOAuthHeaders` 同款基本头；补 phone/email/nickname（响应字段照 xdpool `parseTraeUserInfoResponse`：uid/screen_name/enterprise_id/phone/email，驼峰与下划线两套 key 都试）
- 保留: 无参 `credential()` / `forceRefresh()` / `refreshTokenDead()` 委托 `Slot.ENTERPRISE`（企业调用点零改动）
- 改动: `refresh()` 的个人版分支不再依赖 `isPersonalRt()`（删除该方法与 `exchangeFromRefreshToken`），刷新按槽位固定走对应 Exchange：ENTERPRISE → 企业 body；PERSONAL → 个人版 body
- 改动: `ingestCallbackUrl` / `exchangeFromInput` 不动（企业入口）；个人版粘贴走 `exchangePersonalInput`

- [ ] **Step 1: 写失败测试**（不碰网络：Exchange/GetUserInfo 的 HTTP 部分抽 `postJson` 不可 mock——改为只测可注入逻辑：将 `exchangePersonalInput` 的「先企业后个人」判定抽成 package-private `static boolean isPersonalDeadError(String msg, int code)`（code==30021 或 msg 含 "失效"/"已失效" → true），断言 30021→true、网络超时文案→false、其它 code→false；另测 `Slot` 枚举与无参委托编译通过）
- [ ] **Step 2: 跑测试确认失败**：`mvn -pl app test -Dtest=TraeClientSlotTest` → FAIL
- [ ] **Step 3: 实现**：槽位状态内聚为私有静态类 `SlotState { Credential cached; boolean rtDead; String lastError; long[] usage; long usageAt; }`，`Map<Slot, SlotState>` 初始化两份；`exchangePersonal` body 四字段（见 Global Constraints）；`store()` 加 slot 参数读对应文件。日志仍只打 uid/tenant/expires，不打 token。
- [ ] **Step 4: 跑测试确认通过**
- [ ] **Step 5: Commit** `feat(trae): TraeClient 双槽位状态与个人版 Exchange`

### Task 3: 个人版扫码登录（URL 构造 / state / 回调端点）

**Files:**
- Create: `app/src/main/java/com/cyz/wbgateway/trae/TraePersonalLoginService.java`
- Modify: `app/src/main/java/com/cyz/wbgateway/trae/TraeAdminController.java`
- Modify: `app/src/main/java/com/cyz/config/WebMvcConfig.java`（拦截器放行回调）
- Modify: `env.properties.example`（新增 `wxyd.trae.personal.callback-base-url=`，注释「留空禁用扫码登录，仅粘贴降级」）
- Create: `app/src/test/java/com/cyz/wbgateway/trae/TraePersonalLoginServiceTest.java`

**Interfaces:**
- Consumes: Task 1 的 `save(PERSONAL_FILE, …)` / `load(PERSONAL_FILE)`（指纹先落盘）；Task 2 的 `exchangePersonalInput`
- Produces: `TraePersonalLoginService`（@Component）：
  - `public synchronized String startLogin()` → 校验 `@Value("${wxyd.trae.personal.callback-base-url:}")` 非空（空 → 抛 IllegalStateException「未配置回调地址」）→ 复用/生成个人槽指纹并**立即** `save(PERSONAL_FILE, 仅指纹 payload)` → 生成 state（随机 32 hex）存 `Map<String,long[]>`（state → 过期时间戳=now+10min）→ 返回登录 URL
  - `public synchronized Credential consumeCallback(String url)` → `parseTraeCallback(url)` 校验 → state 存在且未过期且未消费 → 消费（移除）→ `traeClient.exchangePersonalInput(url)`（复用粘贴入口全形态解析）→ 返回凭据；无 state/state 失效 → 抛 IllegalStateException（消息不含 query 内容）
  - `public static JSONObject parseTraeCallback(String url)`（static 便于测试）——照 xdpool `parseTraeCallbackDetailed`：query 解析 `userJwt`/`refreshToken`/`userInfo`/`authCodeInfo`/`code`，refreshToken 缺失时用 userJwt.RefreshToken 兜底，authCode 候选链照 xdpool（含原始 authCodeInfo 兜底）；**authCode 非空时抛 IllegalStateException「上游返回 PKCE 授权码，本实现不支持该流程」**；refreshToken 与 userJwt.Token 全空 → 抛 IllegalStateException「回调未携带 refreshToken / userJwt.Token」
  - `private static String buildLoginUrl(String baseUrl, String machineId, String deviceId, String callbackUrl)`（static 便于测试）——照 xdpool `buildTraeLoginURL` 参数全表：`login_version=1, auth_from=solo, login_channel=native_ide, plugin_version=2.3.62834, auth_type=local, client_id=en1oxy7wnw8j9n, redirect=0, login_trace_id=(machineId+deviceId 取末16位, 不足左补0), auth_callback_url, machine_id, device_id, x_device_id, x_machine_id, x_device_brand=PC, x_device_type=PC, x_os_version=1.0, x_app_version=0.1.52, x_app_type=stable`，host `https://www.trae.cn/authorization`；query 用 `URLEncoder.encode`（UTF-8）
- Produces: 管理端点（`TraeAdminController` 内，路径 `gateway/admin/trae/personal/*`）：
  - `POST personal/login` → 管理员校验 → body 返回 `{loginUrl}`（Result 约定）
  - `GET personal/callback` → **不做管理员校验**；`consumeCallback(request.getQueryString())`（原始 query 整串传入，勿经 Spring 参数绑定解码二次破坏）；成功 → HTML 直出（`@ResponseBody` `text/html;charset=utf-8`）「TRAE 个人版授权成功，可关闭此页」；失败 → 400 HTML「授权失败：{消息}」；**此端点任何日志只打结果与 state 是否有效，不打 query**
- WebMvcConfig: 拦截器 `.excludePathPatterns("/gateway/admin/trae/personal/callback")`

- [ ] **Step 1: 写失败测试**：`buildLoginUrl` 断言（URL 以 `https://www.trae.cn/authorization?` 开头、含 `client_id=en1oxy7wnw8j9n`、`login_channel=native_ide`、`machine_id=<64hex>`、`auth_callback_url` 编码正确）；`parseTraeCallback` 断言（refreshToken 参数直取、userJwt JSON 内 RefreshToken 兜底、userInfo.UserID 解析、无 RT 无 Token 抛异常、仅 authCode 抛 PKCE 异常）
- [ ] **Step 2: 跑测试确认失败**：`mvn -pl app test -Dtest=TraePersonalLoginServiceTest` → FAIL
- [ ] **Step 3: 实现**（三个文件照 Interfaces 签名；state 用 `java.security.SecureRandom`）
- [ ] **Step 4: 跑测试确认通过**
- [ ] **Step 5: Commit** `feat(trae): 个人版扫码登录——登录 URL/state/回调端点`

### Task 4: TraeProvider 双槽路由 + 目录个人版优先

**Files:**
- Modify: `app/src/main/java/com/cyz/wbgateway/trae/TraeProvider.java`
- Create: `app/src/test/java/com/cyz/wbgateway/trae/TraeProviderSlotTest.java`

**Interfaces:**
- Consumes: Task 2 的 `credential(Slot)` / `refreshTokenDead(Slot)`
- Produces: `open()` 路由语义（外部签名不变）：企业槽 `refreshTokenDead()` 为 true 时**不再直接抛 SESSION_DEAD**（token 可能还活着）——改为跳过该槽；先企业槽后个人槽。槽抽取：现有 `open()` 主体抽 `private TraeStream openSlot(Slot slot, List<TraeCatalog.ModelInfo> candidates, JSONObject body, boolean allowModelFallback)`，候选链耗尽抛的 `WbUpstreamException last` 上抛到路由层判定
- Produces: 降级判定 `private static boolean shouldFailover(WbUpstreamException e)` → kind ∈ {HARD_CREDIT, SOFT_RATE, SESSION_DEAD, NOT_FOUND} 或消息含「请先在管理页粘贴凭据」（no_credential）；SERVER/CLIENT/IO 不降级（换 provider 由网关做）
- Produces: `catalog()` 单槽目录：先个人槽 live（凭据来自 `credential(Slot.PERSONAL)`）→ 空则企业槽 live（现状逻辑）→ 仍空则 `enterpriseFallback()`；`source` 标 `personal-live` / `enterprise-fallback` 等
- 保留: `refreshedOnce` / `postChat` / `buildBody` 不动（都吃 `Credential` 参数，槽无关）

- [ ] **Step 1: 写失败测试**（`shouldFailover` 与 `openSlot` 抽取后的判定逻辑是 package-private static / 可测部分）：断言 hard_credit/soft_rate/session_dead/not_found/「请先在管理页粘贴凭据」→ true；server/client → false
- [ ] **Step 2: 跑测试确认失败**：`mvn -pl app test -Dtest=TraeProviderSlotTest` → FAIL
- [ ] **Step 3: 实现**：`open()` 骨架 = `if (!client.isEnabled()) throw …` → candidates 计算（现状不动）→ `for (Slot s : {ENTERPRISE, PERSONAL})`：个人槽先查 `wxyd.trae.personal.enabled` 开关（`@Value("${wxyd.trae.personal.enabled:true}")` 加到 TraeProvider）与 `credential(s)!=null`（null → 跳过该槽）；`openSlot` 抛出的异常 `shouldFailover` 为 true 且还有下一槽 → 记 last 继续；否则抛 last。个人槽失败**不回试**企业槽（槽序固定）。
- [ ] **Step 4: 跑测试确认通过**
- [ ] **Step 5: Commit** `feat(trae): open() 双槽热备路由与目录个人版优先`

### Task 5: 状态/签到双槽化

**Files:**
- Modify: `app/src/main/java/com/cyz/wbgateway/trae/TraeClient.java`（status/checkin 加 slot）
- Modify: `app/src/main/java/com/cyz/wbgateway/trae/TraeCheckinJob.java`
- Modify: `app/src/main/java/com/cyz/wbgateway/trae/TraeAdminController.java`（status 返回双槽）

**Interfaces:**
- Consumes: Task 2 `credential(Slot)` / `refreshTokenDead(Slot)`；Task 1 `load(PERSONAL_FILE)`
- Produces: `public Map<String, Object> status()` 重构为 `{enabled, enterprise:{…现状全部字段…}, personal:{enabled(=personalEnabled 开关), signedIn, user, uid, expiresAtMs, usable, refreshable, refreshTokenDead, refreshError?, checkin:{enabled,checkedIn,dailyCredit}}}`；**顶层 `signedIn`/`user`/`uid`/`enterpriseId`/`credits`/`checkin`/`refreshTokenDead` 字段保留**（值 = 企业槽，兼容现有前端）
- Produces: `public synchronized CheckinStatus checkinStatus(Slot slot)` / `public synchronized Map<String,Object> checkinClaim(Slot slot)`（无参版本委托 ENTERPRISE，保留）；个人槽 credits 展示：签到 status 的 `credits` 字段（余额类字段以 xdpool parse 为准——Task 2 实现时对照 `pack.js` `checkin` 相关 parse 确认字段名，若 status 接口返回余额字段则用之，否则展示 dailyCredit 与 checkedIn）
- Produces: `usage()` 保持企业槽专用（个人槽不调 `ide_user_ent_usage`）
- TraeCheckinJob: `daily()` 循环 `{ENTERPRISE, PERSONAL}` 两槽各跑现有流程（个人槽先查 `wxyd.trae.personal.enabled` 与凭据存在，无凭据跳过）；`lastResult` 改双行文案（企业/个人各一行）
- TraeAdminController: `status` 返回 `client.status()`（新结构）；`credential` 粘贴入口不变（企业）；**新增** `POST personal/credential` → `client.exchangePersonalInput(body.credential)`（降级粘贴入口，管理员校验同现有）

- [ ] **Step 1: 实现**（本任务无独立单测——status 是组装层，验证靠编译 + Task 7；checkin slot 参数逻辑与 Task 2 同模式）
- [ ] **Step 2: 宿主机编译验证**：`mvn -pl app -am test-compile` → BUILD SUCCESS
- [ ] **Step 3: Commit** `feat(trae): status/签到双槽化与个人版粘贴降级入口`

### Task 6: 前端管理页（PC + H5）

**Files:**
- Modify: PC「API 管理 → 积分自动化」页 TRAE tab（定位：`grep -rn "trae" app/src/main/resources/static/*.html` 找到现有 TRAE 企业版卡片所在的 js/html）
- Modify: H5「模型管理」TRAE tab（同上，h5.html 关联 js）

**Interfaces:**
- Consumes: Task 5 的 status 新结构（`personal` 子对象）、`POST personal/login`、`POST personal/credential`、Task 3 的 loginUrl 流程
- Produces: TRAE tab 内新增「个人版」卡片区块：状态行（signedIn/user/expiresAtMs/usable/refreshTokenDead 红字）、「扫码登录」按钮（`POST gateway/admin/trae/personal/login` → `window.open(loginUrl)` 新标签页；未配置回调地址时按钮置灰 title 提示）、降级粘贴输入框（`POST gateway/admin/trae/personal/credential`）、签到信息行；照现有企业版卡片 DOM/样式模式
- Produces: H5 同步一份精简卡片

- [ ] **Step 1: 实现 PC 卡片**（照现有企业卡片复制改造；status 渲染兼容新旧结构——`personal` 缺失时隐藏卡片）
- [ ] **Step 2: 实现 H5 卡片**
- [ ] **Step 3: 人工验证**：页面打开无 JS 报错（用户浏览器确认；或至少 `node -e` 无、跳过——标注为发布后人工检查项）
- [ ] **Step 4: Commit** `feat(trae): 管理页个人版卡片（PC+H5）`

### Task 7: 文档同步 + 整体验证

**Files:**
- Modify: `docs/wbgateway-routing.md`（第八节）
- Modify: `CLAUDE.md` 不动（wbgateway 描述已覆盖）

**Interfaces:**
- Consumes: 全部前序任务

- [ ] **Step 1: 更新 `docs/wbgateway-routing.md` 第八节**：新增「TRAE 个人版双槽位」小节——双文件/双状态结构、扫码登录流程（login URL 参数表指向 Task 3 实现、state 10 分钟单次消费、回调免 Session 靠 state）、降级 kind 集合、目录个人版优先不合并、签到双槽、`wxyd.trae.personal.*` 配置项表、4008 期热备语义；「企业版 vs 个人版实测差异」表补「wxyd 接入形态」列；文档头部版本注记更新（追加日期与一句话）；**记录「TRAE 授权页对非 localhost 回调是否放行 = 待实测」**
- [ ] **Step 2: 宿主机全量验证**：`mvn -pl app -am clean package -DskipTests` → BUILD SUCCESS；`mvn -pl app test` → 全部 PASS
- [ ] **Step 3: Commit**（文档与代码同 commit 纪律：本 commit 仅文档，前序代码 commit 已各自带上对应文档改动的话合并到这里也行——**实际操作：Step 1 的文档改动并入 Task 7 的单次 commit**）`docs(trae): 路由文档同步个人版双槽位设计`
