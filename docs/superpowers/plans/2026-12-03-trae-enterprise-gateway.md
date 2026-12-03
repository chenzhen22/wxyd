# TRAE 企业版接入模型网关 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 新增 `trae-cn` provider（前缀 `trae:`），管理页手动粘贴 refresh_token 接入 TRAE 企业版，进入现有网关路由。

**Architecture:** 照 Qoder 单账号模式：`TraeClient`（凭据/刷新/目录/余额）+ `TraeSseReader`（SOLO SSE→OpenAI chunk）+ `TraeProvider`（UpstreamProvider 实现）+ `TraeAdminController`（管理端点），注册 Bean 即接入路由，路由层零改动。

**Tech Stack:** Java 8 / Spring Boot 2.7 / OkHttp / fastjson2

**Spec:** `docs/superpowers/specs/2026-12-03-trae-enterprise-gateway-design.md`（协议常量以它和 xdpool `vendor/channel-pack/pack.js` trae*.ts 段为准）

## Global Constraints

- Java 8 语法（无 var/switch 表达式/record）；Lombok 可用。
- 统一响应 `com.cyz.pojo.Result`；管理端点仅管理员（照抄 `QoderAdminController.notAdmin`）。
- 日志前缀 `[TRAE]`；对外错误文案不出现 `trae`（`sanitize()` 统一替换）。
- refresh_token 属于秘密：**不落日志**（错误信息只带 HTTP 状态码/响应片段前 200 字符）。
- 无测试目录（`app/src/test` 不存在）：每个任务以 `javac` 可过为验证基线，最终由用户在宿主机 `mvn -pl app -am clean package -DskipTests` 编译。
- 端点常量（xdpool TRAE 产品对象）：agentHost=`https://trae-api-cn.mchost.guru`，oauthHost=`https://api.trae.com.cn`，ugHost=`https://api.trae.cn`，clientId=`en1oxy7wnw8j9n`，appId=`6eefa01c-1036-4c7e-9ca5-d891f63bfcd8`，ideVersion=`0.1.52`，ideVersionCode=`20260811`，deviceBrand=`Apple`，osVersion=`macOS 15.7.4`，UA=`Trae/0.1.52`。
- 文档同步强制：最后一个任务必须更新 `docs/wbgateway-routing.md` 并与代码同一 commit 提交。

## Review Focus

- refresh_token 轮换丢失（响应带新 refresh_token 必须 merge 回写，否则下次刷新死）→ Task 2 步骤 1 断言。
- SOLO SSE 事件名与 data 行不成对/空行分发错位 → Task 4 步骤 1 断言。
- 401 后刷新重试只做一次（防刷新风暴）→ Task 5 open() 实现。
- 未标记 max_mode 的模型绝不能带 1M 参数（上游拒绝）→ Task 3 目录记录 + Task 5 buildBody。
- refresh_token 明文不出现在日志/异常消息 → 全局约束，Task 2/7 code review 检查。

---

### Task 1: TraeCredential — 凭据模型与落盘

**Files:**
- Create: `app/src/main/java/com/cyz/wbgateway/trae/TraeCredentialStore.java`

**Interfaces:**
- Produces:
  - `static synchronized void save(JSONObject payload)` — 原子写 `data/trae/credential.json`（含 version/savedAtMs/payload，照 `QoderDeviceLoginService.persist` 模式）
  - `static synchronized JSONObject load()` — 读 payload，无文件/坏文件返回 null
  - `static class Credential { String accessToken=""; String refreshToken=""; long expiresAtMs; String uid=""; String nickname=""; String enterpriseId=""; String phone=""; String email=""; String machineId=""; String deviceId=""; }`
  - `static Credential fromPayload(JSONObject p)` — 兼容 expires_at 三种形态（epoch ms>1e12 / epoch s / ISO 字符串）

- [ ] **Step 1:** 实现 `TraeCredentialStore`。文件路径照 `QoderDeviceLoginService.storePath()` 模式：`Paths.get(System.getProperty("user.dir"), "data", "trae", "credential.json")`；`atomicWrite` 用临时文件+`Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`。首次生成 machineId/deviceId（32 位 hex 随机，各一次，存进 payload 永久复用）。
- [ ] **Step 2:** 用户宿主机编译验证（随 Task 6 一并编译，本任务不单独提交）。

### Task 2: TraeClient — Exchange/刷新/用户信息/余额

**Files:**
- Create: `app/src/main/java/com/cyz/wbgateway/trae/TraeClient.java`

**Interfaces:**
- Consumes: Task 1 的 `TraeCredentialStore`。
- Produces:
  - `synchronized Credential credential()` — 读 store→`fromPayload`；access_token 临期（<60s）且有 refresh_token 时调 `refresh()`（**rotation merge**：新 access/refresh/expires 覆盖，uid/nickname/enterprise/machine/device 保留；merge 后写回 store）。失败返回旧凭据（可能还活着）；`refreshTokenDead` 标志置位。
  - `synchronized void exchangeFromRefreshToken(String refreshToken)` — 粘贴入口：POST `{oauthHost}/cloudide/api/v3/trae/oauth/ExchangeToken` body `{ClientID, RefreshToken, ClientSecret:"-", UserID:""}` → 解析 `Result.Token/RefreshToken/TokenExpireAt|TokenExpireDuration` → POST 同 host `/cloudide/api/v3/trae/GetUserInfo`（头带 `X-Cloudide-Token`，body `{ReqSource:"IDE",IDEVersion}`，解析 `Result.UserID/ScreenName/EnterpriseID/NonPlainTextMobile/NonPlainTextEmail`）→ 组装 Credential 落盘。HTTP 401/403 或响应无 Token 抛 `IllegalStateException("refresh_token 已失效，请重新获取")`。
  - `synchronized boolean refreshTokenDead()` / `public boolean isEnabled()`（`@Value("${wxyd.trae.enabled:true}")`）
  - `long[] usage()` — POST `{ugHost}/trae/api/v2/pay/ide_user_ent_usage` body `{require_usage:true,req_source:2}`，sum(`user_entitlement_pack_list[].entitlement_base_info.quota.credits_limit - usage.credits_amount`)；返回 `[remaining, -1]`，失败 `[-1,-1]`；缓存 10 分钟。
  - `static String[] soloHeaders(Credential c, boolean stream)` — 照 xdpool `traeSOLOHeaders` 整表：Content-Type/Accept(stream?text/event-stream:application/json)/UA/`Authorization: Cloud-IDE-JWT <token>`/X-Cloudide-Token/X-Ide-Token/X-Uid/X-App-Id/X-App-Version:default/X-Ide-Version/X-Ide-Version-Code/X-App-Version-Code/X-Ide-Version-Type:stable/X-Device-Type:macos/X-OS-Version/X-Device-Brand/Request-Traffic-Type:prod/X-Machine-Id/X-Device-Id。
  - `OkHttpClient http`（connect 15s / read 0=流式不限）与常量供 Task 3/4/5 复用。

- [ ] **Step 1:** 实现（过期时间解析：`TokenExpireAt>1e12` 已是 ms；`>0` 秒×1000；否则 `TokenExpireDuration` 秒；都不给则留 0=未知）。刷新失败分类：HTTP 401/403 或响应体含 `login`/`token 失效`/`unauthorized` → `refreshTokenDead=true`；其它错误保留旧凭据仅打日志。日志绝不包含 token 值。
- [ ] **Step 2:** 随 Task 6 编译验证。

### Task 3: TraeCatalog — 模型目录

**Files:**
- Create: `app/src/main/java/com/cyz/wbgateway/trae/TraeCatalog.java`（implements `ModelCatalog`）

**Interfaces:**
- Produces:
  - `static class ModelInfo { String id; String name; String channel; long contextWindow; long maxOutputTokens; boolean maxMode; long maxModeContextWindow; long maxModeOutputTokens; }` + `List<ModelInfo> getModels()` / `ModelInfo byId(String id)`
  - `static TraeCatalog parse(JSONObject body)` — 照 xdpool `parseTraeBatchModelList`：遍历 `function_configs[].config_info_list[]`，通道白名单优先级 `["solo_agent","solo_work_lite","solo_agent_remote","solo_work_remote","solo_agent_lite","chat_v3","builder_v3","solo_coder","solo_design_lite","solo_design_remote","git_ai","code_reviewer","code_review_summary","multimodal","system_diagnosis"]`（数组下标即 rank）；过滤 `usage!="chat_completion"`、`config_switch===false`、`is_invisible_to_user===true`、`is_custom_model===true`；同 id 多通道时取 rank 最小且带 reasoning_effort_config 的优先；字段：`config_name`/`display_config.display_name`/`context_window_tokens.dev`/`model_detail_list` 优先 `__dev` 后缀条目的 `max_tokens`/`display_config.max_mode`/`context_window_tokens.max`/`__max` 后缀 max_tokens。
  - `static TraeCatalog fallback()` — xdpool 28 条兜底表（去掉 isHidden 条目；glm-5.2/glm-5/glm-5-turbo/DeepSeek-V4-Flash-Official/Doubao-Seed-2.1-Pro 等，contextWindow=200000，maxOutputTokens=32000，channel=`solo_work_lite`）。
  - `source()` 返回 live/fallback；`ids()` 加 `trae:` 前缀；`byId` 同时接受带/不带前缀；`match()` 大小写不敏感；`freeIds()` 返回空（企业版按量计费，无免费模型概念——目录里 creditsRate=0 的模型**不**标免费，避免静默映射把企业额度当免费额度消耗）。

- [ ] **Step 1:** 实现两个构造路径 + 解析。
- [ ] **Step 2:** 随 Task 6 编译验证。

### Task 4: TraeSseReader — SOLO SSE 解析

**Files:**
- Create: `app/src/main/java/com/cyz/wbgateway/trae/TraeSseReader.java`

**Interfaces:**
- Produces:
  - 构造 `TraeSseReader(BufferedReader in)`
  - `JSONObject next()` — 读到下一个 OpenAI 风格 chunk（无则返回 null/EOF）。SOLO 帧格式：`event: <name>` 行 + `data: <json>` 行，**空行分发**（event/data 成对缓冲）。转换：
    - `output` → chunk `choices[0].delta`：`response`→`content`、`reasoning_content`→`reasoning_content`、`tool_calls` 数组归一（`function_call`→`function`，删 `namespace`/`partial_arguments`），带 `index`；
    - `token_usage` → chunk `usage: {prompt_tokens, completion_tokens, total_tokens=prompt+completion}`；
    - `done` → `choices[0].finish_reason`（`stop`/`length`→`length`/`tool_calls`→`tool_calls`，其它透传）；
    - `error` → 抛 `WbUpstreamException`：code 1005 且文案含 plan → `KIND_HARD_CREDIT`；4008 或文案含 quota/exceeded the quota → `KIND_HARD_CREDIT`；4011 → `KIND_SOFT_RATE`；其它 → 按 message 分类（`KIND_CLIENT`）。
  - `static WbUpstreamException classify(int httpStatus, String body)` — 照 xdpool `classifyTraeError`：401/403/含 login token 失效 session → `KIND_SESSION_DEAD`；404 → `KIND_NOT_FOUND`；5xx → `KIND_SERVER`；其它 4xx → `KIND_CLIENT`；1005+plan/4008/quota → `KIND_HARD_CREDIT`；4011 → `KIND_SOFT_RATE`。

- [ ] **Step 1:** 实现（一行 `data:` 解不出 JSON 就跳过；`[DONE]` 忽略——SOLO 不用但防御）。
- [ ] **Step 2:** 随 Task 6 编译验证。

### Task 5: TraeProvider — UpstreamProvider 实现

**Files:**
- Create: `app/src/main/java/com/cyz/wbgateway/trae/TraeProvider.java`

**Interfaces:**
- Consumes: Task 2 `TraeClient`、Task 3 `TraeCatalog`、Task 4 `TraeSseReader`。
- Produces: `@Component @Order(30) public class TraeProvider implements UpstreamProvider`。
  - `id()="trae-cn"`、`displayName()="TRAE"`、`modelPrefix()="trae:"`
  - `catalog()` → `client.catalog()`（TraeClient 加：`synchronized TraeCatalog catalog()`，10min TTL + **空结果也缓存 30s**，失败退 fallback——xdpool 注释明确「空结果不缓存会导致每次列模型都打 HTTP」）
  - `defaultModel()`：目录第一个含 `glm` 的 id，否则首个
  - `usableAccountCount()`：凭据 null 或 refreshTokenDead → 0；否则 1
  - `remainingCredits()`/`creditsExpireAtMs()`（企业资源包无到期时间→`Long.MAX_VALUE`）
  - `accountRows()`：单行 `{id,label:"TRAE 企业版 · "+nickname,source:"manual",credits,expiresAtMs, credentialDeadUntilMs: refreshTokenDead?1:null}`
  - `status()`：enabled/signedIn/user/uid/enterpriseId/expiresAtMs/usable/refreshTokenDead/credits/models/catalogSource
  - `open(chain, openAiBodyJson, allowModelFallback)`：
    1. 过滤链内 `owns()` 的模型（都无→`KIND_NOT_FOUND`）；`refreshTokenDead`→`KIND_SESSION_DEAD`（「登录态失效，请在管理页重新粘贴凭据」，sanitize 会抹掉细节）
    2. 按目录顺序对每个候选：buildBody（OpenAI 体→SOLO 体，见下）→ POST `{agentHost}/api/agent/v3/llm_utils_chat`（soloHeaders, stream）→ **prefetch 首帧**（非 2xx 先 `classify(status, body)`；首帧是 error 事件则异常已在 next() 抛出）→ 成功返回 `TraeStream`
    3. 401/403：刷新一次重试一次（`refreshedOnce` 标志，防风暴）；刷新失败→`KIND_SESSION_DEAD`
    4. `KIND_HARD_CREDIT`/`KIND_SOFT_RATE`：换下一候选；`KIND_SESSION_DEAD`/`KIND_NOT_FOUND`：直接抛；其它 client 失败仅 `allowModelFallback` 时换下一候选
  - **buildBody**（private，算法固定）：`function`=该模型目录条目的 channel（缺失→`solo_work_lite`）；`config_name`/`model`=去前缀后的 id；`stream=true`；messages content 字符串→`[{type:"text",text}]`；assistant 消息 `tool_calls[].function`→`function_call`；`tools[].function.parameters` 对象→`JSON.stringify`；`tool_choice`："none"→删 tool_choice+tools、"auto"/"required"→透传、`{type:"function"}`→函数名字符串；`max_tokens` clamp ≤64000；**仅当目录条目 `maxMode===true`** 追加 `model_auto_selection:{strategy:"max",fallback_to_advance_model:null,entitlement_id:null}`、`model_selection_strategy:"max"`、`mode_type:1`、`context_window_size:maxModeContextWindow||1000000`、`prompt_max_tokens:936000`、`max_tokens:maxModeOutputTokens||64000`
  - 内部类 `TraeStream implements ProviderStream`：`usedModel()`=实际 id（带前缀）、`account()="manual"`、`read(onChunk)` 循环 `TraeSseReader.next()` 转发（`WbUpstreamException` 包成 IOException 抛出——已出字不能换路由）、`close()` 关 resp/body。
- Modify: `app/src/main/java/com/cyz/wbgateway/WbGatewayChatService.java:470` — `sanitize()` 正则改为 `workbuddy|qoder(-cn)?|trae(-cn)?`

- [ ] **Step 1:** 实现 `TraeProvider` + `sanitize()` 修改。
- [ ] **Step 2:** 随 Task 6 编译验证。

### Task 6: TraeAdminController — 管理端点

**Files:**
- Create: `app/src/main/java/com/cyz/wbgateway/trae/TraeAdminController.java`

**Interfaces:**
- Consumes: Task 2 `TraeClient`。
- Produces: `@RestController @RequestMapping("gateway/admin/trae")`（`notAdmin` 照 `QoderAdminController`）：
  - `POST credential` body `{refreshToken}` → `client.exchangeFromRefreshToken(...)` → 返回 status；`IllegalStateException` → `result.setErrorEnum(ErrorEnum.ERROR000015)` + errorMsg
  - `GET status` → `client.status()`（enabled/signedIn/user/uid/enterpriseId/expiresAtMs/usable/refreshTokenDead/credits/creditsError/models/catalogSource）
  - `POST models/refresh` → 清目录缓存重拉，返回模型数

- [ ] **Step 1:** 实现三个端点。
- [ ] **Step 2:** **编译验证（通知用户在宿主机执行）**：
  ```bash
  mvn -pl app -am clean package -DskipTests
  ```
  Expected: BUILD SUCCESS。编译通过后继续 Task 7。
- [ ] **Step 3:** `git add` 本任务与前面任务的全部新文件 + sanitize 改动，`git commit -m "feat: 模型网关接入 TRAE 企业版（手动粘贴凭据）"`

### Task 7: 前端管理页 + 文档

**Files:**
- Modify: `app/src/main/resources/static/api.html`（积分自动化卡片下方或「备用通道」tab 内加 TRAE 区块）
- Modify: `app/src/main/resources/static/Assets/js/gateway.js`
- Modify: `app/src/main/resources/static/Assets/js/h5-modelmanage.js`
- Modify: `docs/wbgateway-routing.md`

**Interfaces:**
- Consumes: Task 6 端点。
- Produces: PC「API 管理」页与 H5「模型管理」页各一张 TRAE 卡片。

- [ ] **Step 1: api.html** — `gwAutoQoder` 同级（`</div>` 之后、`</div></div>` 收尾前）加 `gwTraeBlock`：卡片 `gwTraeCard`（加载中…）+ 按钮 `gwTraeSaveCred`（🔑 粘贴凭据）、`gwTraeRefresh`（刷新状态）+ `mm-note gwTraeStatus`。
- [ ] **Step 2: gateway.js** — 照 Qoder 卡片模式：
  - `loadTraeStatus()`：`$.ajax({url:'gateway/admin/trae/status', cache:false})` → 渲染卡片（登录态/uid/企业ID/额度/有效期/目录来源；`refreshTokenDead` 时红字「凭据已失效，请重新粘贴 refresh_token」）
  - `gwTraeSaveCred`：`prompt()` 输入 refresh_token → `postJSON('gateway/admin/trae/credential',{refreshToken})` → 成功/失败提示 + 重拉 status（**输入框内容不写入任何日志，失败提示不回显 token**）
  - `gwTraeRefresh` → `loadTraeStatus()`；进入 auto tab 时懒加载一次
- [ ] **Step 3: h5-modelmanage.js** — `h5MmQoderCard` 容器后加 `h5MmTraeCard`，同模式渲染（移动端只读状态 + 粘贴按钮，复用同一端点）。
- [ ] **Step 4: docs/wbgateway-routing.md** — 按 CLAUDE.md 强制约束同步：
  1. 源码地图加 4 行（trae/TraeClient、TraeCatalog、TraeSseReader、TraeProvider、TraeAdminController）
  2. 架构图加 `TraeProvider`（`trae:` 前缀）
  3. 新章节「TRAE 通道的特殊之处」：协议端点表、refresh_token 轮换 merge、SOLO SSE 事件、max_mode 条件、错误分类表、粘贴凭据流程
  4. 第九节决策图 Qoder 行下加 TRAE 行；错误脱敏一节补 `trae`
  5. 文档头部版本说明加本次改动摘要与日期 2026-12-03
- [ ] **Step 5:** 通知用户宿主机重新编译 + 上传 jar 验证；验证通过后 `git add` 前端与文档，`git commit -m "feat: TRAE 管理页卡片与网关文档同步"`

## 验证清单（最终，用户执行）

1. 宿主机 `mvn -pl app -am clean package -DskipTests` → 上传 jar 重启
2. 管理页粘贴 refresh_token → status 显示 uid/企业 ID/额度
3. 目录出现 `trae:` 前缀模型；用网关 key 发 OpenAI + Anthropic 各一条流式请求走通
4. 企业资源包额度在账号池/管理页正确显示；错误文案无 `trae` 字样
