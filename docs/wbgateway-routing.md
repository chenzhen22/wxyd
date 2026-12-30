# 模型网关路由机制（wbgateway）

> **维护约定（强制）**：任何涉及 `com.cyz.wbgateway` 包的代码改动（含 provider 新增/调整、
> 候选链逻辑、账号池、协议转换、开关语义、错误分类），**动手前必须先读本文件**；
> **改完后必须同步更新本文件**，保持与实际代码一致。详见仓库根 `CLAUDE.md` 的
> 「文档同步约束」一节。
>
> 文档基于 `V4.0` 分支、代码版本截至 2026-12-25（**TRAE agent v3 通道**——llm_utils_chat
> 被上游大面积 4011 拦后 openSlot 默认改走 create_agent_task（AES-GCM 封包+flatten 压缩，
> 照 xdpool traeAgentV3 移植，图片请求回退旧通道）；**TRAE 个人版：storage.json 提取通道**——
> 授权页实测确认 solo 浏览器授权硬编码仅允许 127.0.0.1 回调（扫码通道废弃），新增
> `TraeStorageDecryptService` 解密 TRAE IDE 本机 storage.json 的 iCubeAuthInfo 提取凭据落个人槽
> （RT 绑真 IDE client_id=ono9krqynydwx5，Credential 新增 clientId 字段）；
> 此前 2026-12-24 **TRAE 个人版双槽位接入**：个人版
> credential-personal.json 独立槽位 + 浏览器扫码登录（一次性 state 10 分钟 + 免 Session 回调 +
> 粘贴降级，照 xdpool trae-auth.ts）+ 企业→个人热备路由 + 个人版优先目录 + 双槽签到，
> 见第八节；此前 2026-12-16 **TRAE 每日自动签到**：TraeCheckinJob
> 9/19 点档 + TraeClient checkin status/claim + xdpool 派生头复刻，企业账号每日 +50 credits
> 续命 4008 判死；同日**设备形状对齐**（xdpool #278 同步）：新登录 64 hex machineId +
> 15 位首位非 0 数字 deviceId，旧形状凭证不原地改绑；同日**TRAE 4008 排查记录入档**：
> 客户端 vs API 形态判定差异、tunnel 准入结论、回调 URL 实操、扩展桥方案终止，见第八节；
> 此前 2026-12-11 **TRAE 企业额度空列表修正**：不限量套餐
> 返回空资源包列表，此前误判「额度 0/用完」，现返回 -1 显示「不限/额度未知」。此前 2026-12-08
> **积分自动化节奏伪装**（xdpool 457f68d 同步，
> 原 3.0.7 基线上游新增的修复，见第十四节「节奏伪装」）：固定 800ms 间隔 + 精确整点触发
> 是风控机器签名（xdpool 实测 27/38 账号 refresh token 集中吊销），改为「基础 6s + 0~6s 均匀
> 抖动」账号/领奖/链间节奏 + 槽位确定性分钟偏移（FNV-1a(日期T小时) mod 46，同小时各任务共享
> 同一偏移，KINDS 顺序里 events 先于 tasks 的当场收奖链不变）；应急开关
> `wxyd.wbgateway.automation-legacy-pacing=true` 还原旧节奏。此前 2026-12-04：新增 TRAE
> 企业版通道（手动粘贴凭据（回调整段 URL/裸 JWT/refresh_token 三形态自动识别）+ 企业版
> Exchange 轮换刷新 + SOLO 协议对话，provider=`trae-cn`，模型前缀 `trae:`；企业版协议差异
> 实测记录见第八节；`priority_providers` 账号最优先配置（V34）+ TRAE 展示链 byId 匹配修复 +
> 企业额度查询补带 soloHeaders 鉴权 + 账号池展示行启停只对 WorkBuddy 池账号渲染；
> 2026-11-30 同步 xdpool 3.0.7：Codex CLI 三条 11128 指纹改写、积分业务码 14018/14003
> 优先匹配、风控码补 11141）。
> 前次改动：用量表实际模型改记真实上游模型 + 账号池单账号启停开关 + 调用明细加 ID 列；
> 开关关=只能用免费模型（两处付费回退泄漏收紧）+ Qoder 免费日额度只屏蔽免费模型。

---

## 一、整体架构

```
客户端（Anthropic 协议 / OpenAI 协议）
   │
   ▼
入口层  WbAnthropicController (/anthropic/**)  ──┐
        WbOpenAiController    (/openai/**)     ──┤ x-api-key / Bearer 鉴权
   │                                             │ 查 wb_gateway_key
   ▼                                             ▼
协议归一  WbProtocol.openAiInboundToAnthropic()
   │    （OpenAI 入站先转内部 Anthropic 形态，之后两协议共用同一管线）
   ▼
执行核心  WbGatewayChatService.execute()
   │    「模型候选链」+「对外模型名」决策 + 用量记录 + 输出
   ▼
ProviderRegistry  resolve() / candidates()
   │    跨 provider 择优 + 合并目录
   ├──► WbWorkBuddyProvider（账号池，多账号轮换）
   ├──► QoderProvider       （单账号，COSY 协议）
   └──► TraeProvider        （单账号手动凭据，SOLO 协议）
            │
            ▼
       上游 SSE ──► WbUpstreamSseReader / QoderStream 双层解包
                ──► WbAnthropicSseWriter / WbOpenAiSseWriter 按协议输出
```

关键设计：**网关只依赖 `UpstreamProvider` 接口**（`provider/UpstreamProvider.java`）。
新增一种上游（再买个渠道、接个中转站）只需实现该接口并注册为 Spring Bean，路由层零改动。

### 源码地图

| 文件 | 职责 |
|------|------|
| `controller/WbAnthropicController.java` | `/anthropic/v1/messages` 入口，自带 key 鉴权 |
| `controller/WbOpenAiController.java` | `/openai/v1/chat/completions` 入口（兼容误配 base_url 的客户端） |
| `WbProtocol.java` | 协议互转、token 估算、消息脱毒、双协议响应组装 |
| `WbGatewayChatService.java` | **路由决策核心**：候选链、provider 选择、重试、用量记录 |
| `provider/UpstreamProvider.java` | provider 抽象（目录/归属判定/发起流/诊断） |
| `provider/ProviderRegistry.java` | provider 注册、合并目录、跨 provider 择优排序 |
| `provider/CompositeCatalog.java` | 跨 provider 同名模型合并 |
| `provider/FreePriority.java` | 免费模型手动优先级排序 |
| `provider/WbWorkBuddyProvider.java` | WorkBuddy 适配器（账号池容错在内部完成） |
| `WbWorkBuddyClient.java` | WorkBuddy HTTP 客户端、目录拉取、令牌刷新 |
| `WbBrowserLoginService.java` | 浏览器扫码/网页登录（buddy-oauth 协议），凭据注入账号池 |
| `pool/WbAccountPool.java` | 多账号池：扫描/合并/冷却/持久化/注入 |
| `pool/WbAtRestKeyService.java` | at-rest 密钥（账号池读取用） |
| `pool/WbAuthParser.java` | 桌面 App auth 文件解密解析 |
| `pool/WbGrowthClient.java` | 成长体系端点（签到/任务/连登/猫猫/补偿）+ **事件链上报**（desktop/web 指纹、外观、专家市场、真实会话打开） |
| `pool/WbTaskEventChains.java` | 客户端评分任务的**事件链构造器**（xdpool task-events.ts 移植，纯数据） |
| `pool/WbCreditAutomationService.java` | 积分自动化调度（checkin/report/events/tasks/streak/travel/compensation 七类 job） |
| `qoder/QoderProvider.java` | Qoder 适配器（单账号 + 双层 SSE + prefetch） |
| `qoder/QoderClient.java` | Qoder HTTP 客户端、COSY 协议、签到；凭据来源 config > device > desktop |
| `qoder/QoderDeviceLoginService.java` | Qoder device login（PKCE + poll + 凭据持久化 + rotation merge 刷新） |
| `trae/TraeProvider.java` | TRAE（企业版）适配器（单账号手动凭据 + SOLO SSE + prefetch + max_mode 条件追加） |
| `trae/TraeClient.java` | TRAE HTTP 客户端：ExchangeToken 换取/轮换刷新（merge 回写）、GetUserInfo、企业资源包余额、SOLO 鉴权头 |
| `trae/TraeCatalog.java` | TRAE 模型目录：通道白名单优先级合并 + 兜底表；企业版无免费模型（freeIds 恒空） |
| `trae/TraeSseReader.java` | TRAE SOLO SSE 解析（event/data 空行分发）+ HTTP/事件错误分类 |
| `trae/TraeCredentialStore.java` | TRAE 凭据落盘（data/trae/credential.json，原子写；machineId/deviceId 首次生成永久复用） |
| `trae/TraeAdminController.java` | TRAE 管理端点（粘贴凭据/状态/刷新目录，仅管理员） |
| `trae/TraeCheckinJob.java` | 每日自动签到（9/19 点档，cron 分钟 17 = slotMinuteOffset 派生；企业账号每日 +50 credits，claim 后 4008 解除） |
| `WbUpstreamException.java` | 上游失败分类（kind）与对外 HTTP 映射 |
| `WbAnthropicSseWriter` / `WbOpenAiSseWriter` | 双协议流式输出 |
| `WbUpstreamSseReader.java` | WorkBuddy SSE 解包 |

---

## 二、两个配置开关（路由的「总阀门」）

都存在 `wb_gateway_config`（id=1），可**全局**配置，也可**按 Key 覆盖**：

| 配置 | 含义 |
|------|------|
| `model_switch` 模型开关 | **开** = 用户自选模型；**关** = 静默映射到免费模型 |
| `free_priority` 免费优先级 | 逗号分隔的手动模型顺序，管理员可控 |
| `fallback_models` 兜底模型 | 逗号分隔的付费模型顺序；请求模型与免费模型都失败后的最后手段，空=不启用（2026-10-30） |
| `priority_providers` 账号最优先 | 逗号分隔的 provider id（如 `trae-cn`）；候选排序后把配置的**可用** provider 置顶（组内保持可用性排序），空=自动（2026-12-04，V34 迁移） |

**Key 级覆盖优先**（`WbGatewayChatService.java:82-85`）：

```java
Integer keyOverride = key.getModelOverride();   // 1=开 0=关 null=跟随全局
boolean switchOn = keyOverride != null ? keyOverride == 1
                                       : !Integer.valueOf(0).equals(wbGatewayMapper.queryModelSwitch());
```

此外每个 Key 还能**绑定固定模型**（`key.model`）。若 Key 绑了模型而请求带了不同的模型
→ 直接 400 `model_mismatch`；Key 未绑定 = 「跟随系统」，不校验用户请求的模型。

---

## 三、模型开关开启时（用户自选模型）

代码：`WbGatewayChatService.java:113-152`

**候选链构建：**

1. 先在合并目录里找 Key 绑定的模型，其次找请求的模型 → 命中即作为链头，
   `publicModel` = 规范展示名；
2. **都没命中（请求模型不在目录）→ 用免费模型兜底**，不再回退路由 provider 的默认付费模型
   （2026-10-29 调整；此前会落到 `wxyd.wbgateway.default-model`，典型现象是客户端写
   `claude-sonnet-5` 却被 `glm-5.3` 应答）。免费链按 `free_priority` 取全部 provider 的免费
   模型，取不到再退该 provider 自己的免费模型；**全网没有免费模型 → 503**
   （errorKind=`no_free_model`）。`publicModel` 仍是客户端请求的名字；
   **其后还会追加管理员配置的「兜底模型」**（`fallback_models`，2026-10-30 新增）：只在请求模型与
   免费模型都失败时才轮到，按配置顺序尝试，默认空=不启用。
3. **链头免费 → 到此为止**，不追加候选（`chain = [请求模型]`）；
4. **链头是计量模型 → 追加同 provider 的免费模型作为兜底链**，按 `free_priority` 排序，
   末尾再追加「兜底模型」（`fallback_models`）：

```
chain = [用户要的模型, 免费模型A, 免费模型B, ...]
```

含义：用户明确要付费模型时尊重选择；真失败了（欠费/限流）再降级到免费模型顶上，
保证可用性。

**注意**：开关开启时 `allowModelFallback = !switchOn = false`（不允许 provider 内部自己换模型），
但**候选 provider 覆盖整条链**：链上任意模型有货的通道都会进入候选，按「谁手里有更靠前的链上模型」排序
（2026-10-30 修）。只按链头找 provider 的话，链尾的免费兜底 / 兜底模型落在别的通道时永远接不到。

---

## 四、模型开关关闭时（静默映射免费模型）

代码：`WbGatewayChatService.java:139-167`

这是「用户看不到实际模型」的模式：

1. 若请求/选中的模型**本身就是免费** → 直接用它，不映射；
2. 否则 → **静默映射**：链 = 全部 provider 的免费模型（按 `free_priority` 跨 provider
   排序）；**全网没有免费模型时直接 503 报错**（errorKind=`no_free_model`），
   绝不静默使用付费模型（2026-10-23 收紧，原先会退回默认付费模型）；
3. 某个 provider 没有链上免费模型时，用**它自己的免费模型**接住；
   连自己的免费模型也没有 → 该 provider 不参与兜底（原先会退回其默认付费模型，
   同步收紧）；
4. **响应回写用户视角的名字**（`publicModel` 仍是用户请求的那个），用户完全无感。

对应提交 `8a74e20`「静默映射支持失败续切 + 请求免费模型直连」。

---

## 五、Provider 选择：三层择优

### 5.1 合并目录 `CompositeCatalog`（同名模型只展示一条）

`provider/CompositeCatalog.java:32-69`

跨 provider 建目录时，按 `normalize()`（忽略大小写/空格/连字符/点）合并同名模型：

- `qoder:GLM-5.3` 与 `glm-5.3` → **合并为一个 Group**；
- **展示 id 规则**：有无前缀的 provider（WorkBuddy）同名时用它的原生 id
  （兼容存量 API Key），否则用去掉前缀的名字；
- 每个 Group 记住 `nativeByProvider: {workbuddy→"glm-5.3", qoder-cn→"qoder:GLM-5.3"}`，
  请求命中后按账号状况选实际 provider。

模型 id 前缀机制（`UpstreamProvider.owns()`）：带前缀的只归该 provider（Qoder 用
`qoder:`），无前缀的归无前缀 provider——**路由不硬编码厂商名**。

### 5.2 候选 provider 排序 `ProviderRegistry.candidates()`

`provider/ProviderRegistry.java:98-142`，无厂商特判的通用规则：

| 优先级 | 规则 |
|--------|------|
| 1 | **免费优先于计量** |
| 2 | 都计量时，**积分到期早的先消耗**（未知到期视为最晚） |
| 3 | 静默映射时（模型不在任何目录），**优先选手里有免费模型的 provider** |
| 4 | 同档位按**可用账号数**、**剩余积分**降序 |

不可用的（`usableAccountCount()==0` 或余额明确为 0）排到最后仅作兜底。
评分缓存 10 分钟，不会每请求都查余额。

### 5.3 最终 provider 选择 + 静默模式追加兜底

`WbGatewayChatService.java:171-218`

```java
candidates = providers.candidates(chain.get(0));      // 链头模型在哪些 provider 有货
if (!switchOn) {                                       // 静默模式：追加所有其它 provider
    for (p : providers.candidates(null)) if (!candidates.contains(p)) candidates.add(p);
    candidates.sort(按 firstChainIndex);               // 手里有更靠前免费模型的先上
}
applyPriorityProviders(candidates, priorityProvidersCsv);  // 账号最优先（2026-12-04）：
    // 管理员配置的 provider（如 trae-cn）若可用 → 置顶（组内保持可用性排序）；
    // 不可用的不给优先（MAX_VALUE-1 < 可用非优先的 MAX_VALUE），不会挡住其它可用通道
```

然后**逐个 provider 尝试**，把展示链翻译成该 provider 的原生链
（`catalog.nativeIdFor(display, p.id())`，缺失时退回 `p.catalog().match()`）。
某个 provider 连这些模型都没有 → 用它自己的免费模型接住（连免费模型都没有就不参与兜底，
不再退默认付费模型）。

**TRAE 接展示链的注意点（2026-12-04 修）**：合并目录的展示 id 无前缀（如 `glm-5.3`，
WorkBuddy/Qoder 无前缀优先展示），`TraeProvider.open()` 用 `catalog.byId()`（内部去前缀）
匹配而不是 `owns()` 过滤——否则 `owns("glm-5.3")=false` 会把 TRAE 挡在候选链外，
只有显式写 `trae:glm-5.3` 才接得到。上游 `config_name` 发的是**去前缀裸名**（`glm-5.3`）。

**失败重试的 kind 判定**（`WbGatewayChatService.java:208-214`）：

| kind | 含义 | 换下一个候选？ |
|------|------|----------------|
| `soft_rate` | 429 模型级限流 | ✅ |
| `session_dead` | 登录态失效 | ✅ |
| `server` | 上游 5xx | ✅ |
| `hard_credit` | 402 积分/当日额度用尽 | ✅（其它通道通常还能接） |
| `client` | 参数/拦截类 | 仅静默模式（用户看不到模型，被拦截也换） |
| `not_found` | 模型不存在 | ❌ 直接断 |

---

## 六、WorkBuddy 内部：账号池容错（provider 自治）

`provider/WbWorkBuddyProvider.java:110-227` —— 候选链推进在 provider 内部完成，
网关只拿最终的流。

```
for 每个候选模型:
    acquireAccount(model) ──► WbAccountPool.pick() 跳过冷却账号
         │ 无可用账号（全部冷却）→ 换下一个候选模型（不同模型限流桶不同）
         ▼
    chatStream(cred, body)
         │ 成功 → onSuccess() → break
         ▼ 失败
    session_dead → refreshAccount() 刷新令牌重试一次（refreshedOnce）
                    刷新失败 → 先轮换同账号备用凭据，全部失效才 onCredentialDead()
    soft_rate(429) → onModelRateLimited() 模型级冷却 60s → 换号（最多 8 次）
    hard_credit(402) → onHardCredit() 账号级冷却 5min → 换号
    account_blocked(403 风控) → onAccountRestricted() 冷却 6h → 换号（重登/换令牌无效）
    client + 拦截 → 降指纹重试两级（见下）→ 仍失败 → 换下一个候选模型
    其它可重试 → 换下一个候选模型
```

**冷却时长**（`WbAccountPool.java:37-44`）：模型级 429 冷却 **60s**；积分耗尽账号级
**5min**；登录态判死 **30min**（只有重登能解）；**账号被上游风控限制（403「账号存在异常行为」）6h**
——重登拿到的新令牌一样会被拦，只能去 WorkBuddy 端申诉，因此冷却语义与「登录态失效」分开
（`onAccountRestricted` vs `onCredentialDead`），界面也分开展示「⛔ 账号被限制（需申诉）」/
「⚠ 登录态失效」。

**同一账号可挂多份凭据（2026-10-29）**：桌面快照与浏览器扫码登录各算一份，按来源分档
`live 文件 > browser-login > 历史快照`（`freshness()`；档内再看 `lastRefreshAtMs`，
过期时间只作兜底——上游吊销令牌时不改写 expiresAt，死令牌可能显示得更晚过期）。
主凭据被判死先轮换备用（`rotateCredential`，最多 8 次），全部失效才判死整个号。
想彻底移除某个号用管理端点 `gateway/admin/pool/remove`：写进 store 的 `excluded` 排除表，
重扫不再自动加入，同账号重新扫码登录即解除。

**上游 11128 指纹拦截**：请求发出前由 `WbProtocol.sanitizeOpenAiMessages` 按改写表主动清洗
system 与 assistant 内容（支持 content 数组块）；仍被拦时 provider 内再做两级降指纹重试
（逐句剔除 → system 换中性）。改写表见 `WbProtocol.FINGERPRINT_REWRITES`（2026-11-30
同步 xdpool 3.0.7，补 Codex CLI 开场白三条指纹——上游按首段整体比对，改写开头小句即可）。

**错误分类的业务码优先（2026-11-30 同步 xdpool 3.0.7）**：`WbWorkBuddyClient.classify`
在文案标记之前先匹配稳定业务码——积分耗尽 `14018`/`14003`（`HARD_CREDIT_CODES`，
上游改文案不改码）；403 风控码扩为 `11140` + `11141`。

**单账号启停开关（2026-10-23 新增）**：`WbPoolAccount.enabled`（默认 true），
关闭后 `pick()` / `available()` 直接跳过该账号——模型调用不再使用它，但**展示、
积分查询、令牌刷新不受影响**（bridgeStatus 的 healthy 计数也排除停用账号）。
入口：管理端点 `gateway/admin/pool/enabled`（仅管理员，body: `{id, enabled}`）+
PC「账号池」页签 / H5「账号池」卡片的「启用」勾选框。**勾选框只对 WorkBuddy
池账号渲染**（`gateway/status` 聚合列表里，WorkBuddy 行带 `removable:true` 标记；
Qoder/TRAE 展示行 id 是 provider id，不在池里，前端显示「—」，不渲染开关）。
`pool/enabled` 收到非池 id 时返回「账号不在池中（可能已删除，或该行不支持启停）」。
状态持久化到
`data/wb-pool/accounts.json`（旧 store 无该字段视为启用），扫描合并/浏览器重登
覆盖凭据时均保留原开关值。

**判死（`credential_dead`）有两条独立触发链**，都收敛到 `onCredentialDead()`：

1. 对话路径：`WbWorkBuddyProvider.open()` 内 session_dead → 刷新一次失败；
2. **积分查询路径**（无对话也会触发）：管理页轮询 `bridgeStatus()` →
   `creditsFor()` 查积分 401 → 刷新一次失败 → 判死
   （`WbWorkBuddyClient.java:219-227`）。日志关键字
   `积分查询 401 且刷新失败：<具体原因>`。

**排查判死**：看日志 `登录态被上游判死` 行的原因后缀——
`refresh 无 accessToken（需重新登录）` / `no refresh token` = 真过期，需桌面 App 重登；
每次冷却到期（30min）后立刻再次判死 = 同样是真过期（刷新永久失败）；
偶发一次、之后不再出现 = 上游抖动误判，会自愈。

账号来源：扫描桌面 App 的 auth 目录（live 文件 + 历史 `.info` 快照），按计费身份合并
去重，与本地 `data/wb-pool/accounts.json` 双向合并（刷新出的令牌跨重启存活），
TTL 5 分钟重扫。

---

## 七、Qoder 通道的特殊之处

`qoder/QoderProvider.java`

- **单账号**凭据 + COSY 协议，**双层 SSE 解包**（data 帧的 `body` 字段本身是
  OpenAI chunk JSON 字符串）；
- **`prefetch()` 预读首帧**（`QoderProvider.java:196-200`）：把上游「排队失败」信封
  （code=10605）在 open 阶段就转成 `soft_rate`，让网关**还没写响应头**就能换模型/
  换 provider。否则会变成流里的解析错误 → 502；
- **免费额度日计数用尽 → 只屏蔽免费模型**（`markCreditExhausted`，2026-10-23 调整）：
  触发后至次日 00:05 期间，`open()` 对**纯免费模型请求**直接抛 `soft_rate` 让网关换
  provider；**链里含付费模型时照常尝试**（付费模型不消耗免费日计数）。此前行为是
  整天拉黑整个通道——主账号池停用/冷却时备用通道也接不住，已修正。
  只有「daily count / billing / credit usage limit」类才触发，单个模型欠费不黑掉通道；
  `usableAccountCount()` 在拉黑期间仍有付费模型时返回 1，不影响 provider 排序。
  拉黑状态在内存（重启即清），管理员可重启立即恢复探测。

---

## 八、TRAE（企业版 + 个人版双槽位）通道的特殊之处

`trae/` 包，2026-12-03 新增（同日实测打通企业版 glm-5.3 全链路）。单账号**手动凭据**：
管理员在管理页粘贴凭据（三种形态自动识别：**IDE 登录回调整段 URL**（含 userJwt，最稳）/
裸 JWT / refresh_token），wxyd 自行解析或 Exchange 并落盘 `data/trae/credential.json`；
无浏览器授权流程（结构上留了口子，后续可照 QoderDeviceLoginService 模式加）。
协议照 xdpool `vendor/channel-pack/pack.js` 的 trae*.ts + 企业版实测差异（见下）。

### 企业版 vs 个人版实测差异（2026-12-03，重要）

| 项 | 个人版（xdpool） | 企业版（实测，TenantID 439036672） |
|------|------|------|
| ExchangeToken | `api.trae.com.cn`，body 带 ClientID/ClientSecret:"-" | **`console.enterprise.trae.cn`，body 只有 `{RefreshToken}`**（响应信封 `{code:0,Data:{Token,RefreshToken,...}}`；code=30021=RT 失效） |
| 控制台「个人令牌」页 | — | **签发的 API token 不能当 IDE 凭据**（batch_get_detail_param 实测 401） |
| IDE 模型目录 | batch_get_detail_param 下发完整列表 | **企业租户返回空**——模型名直传，目录走内置表 `TraeCatalog.enterpriseFallback()`（glm-5.3/Doubao/Kimi/DeepSeek 等 17 个（2026-12-11 补 glm-5.3-flash），channel=solo_agent） |
| 模型名形态 | 目录 config_name | **个人目录大驼峰 Doubao 名 4001；小写 `glm-5.3` 实测可通**（真实上游 `ep-…` 端点） |
| 对话 | 同端点同协议 | 同端点同 SOLO SSE；**必须带全套版本头（X-App-Version-Code 缺了报 4001 binding）**；4011 有时是参数错不是限流（换对模型名即通） |
| refresh_token 生命周期 | 轮换 | 轮换（一次有效，换新必须回写）；**IDE 回调里的 userJwt.Token 直用 14 天**（payload.data.user_id/tob_tenant_id 可解析 uid/租户） |
| **wxyd 接入形态** | **个人版=单槽扫码登录 + 粘贴降级**（2026-12-24 起，见下「TRAE 个人版双槽位」） | **企业版=单槽手动粘贴**（2026-12-03 起现状不变） |

### TRAE 个人版双槽位（2026-12-24）

企业租户 4008（tunnel 准入）期间通道全死、只能等月度包刷新——接入**个人版账号做企业版热备**。
设计照 xdpool `vendor/channel-pack`（trae-auth.ts / trae-product.ts），spec 见
`docs/superpowers/specs/2026-12-24-trae-personal-design.md`。

**双槽结构（`TraeClient.Slot`）**：

- `ENTERPRISE` = `data/trae/credential.json`（现状不动）；`PERSONAL` = `data/trae/credential-personal.json`（物理隔离，绝互不覆盖）。
- 无参方法（`credential()`/`refreshTokenDead()`/`forceRefresh()` 等）= **企业兼容层**，一律委托 `Slot.ENTERPRISE`，企业路径行为零变化。
- 个人槽不走 `ide_user_ent_usage`（企业额度端点对个人槽直接跳过），额度展示用签到 status 接口的余额字段。

**扫码登录流程（`TraePersonalLoginService`）**：

1. `env.properties` 配 `wxyd.trae.personal.callback-base-url`（**留空即禁用扫码登录**，只剩粘贴降级）——不从请求 Host 动态推导（反代/双栈易拼错）。
2. `POST gateway/admin/trae/personal/login` → 校验 base-url 已配置 → 复用/首次生成个人槽设备指纹并**立即落盘（凭据字段之前）** → 生成一次性 state（32hex，**10 分钟有效、单次消费**）→ 返回登录 URL（管理页新标签页打开）。
3. 登录 URL = `https://www.trae.cn/authorization`，参数照 xdpool `buildTraeLoginURL`（login_version/auth_from=solo/login_channel=native_ide/plugin_version/client_id/machine_id/device_id/x_* 头参数/login_trace_id=machineId+deviceId 末 16 位）；**state 预置在 auth_callback_url 的 query 里**（`{base}/gateway/admin/trae/personal/callback?state=<32hex>`）——TRAE 回调时会把它的参数追加到该 URL 之后，state 随原 query 回来。**state 依赖 TRAE redirect 保留预置 query，若上游丢弃则扫码显式失败退粘贴**。
4. TRAE 授权页扫码/手机号登录 → 浏览器打 `GET gateway/admin/trae/personal/callback`（**免管理员 Session**——`WebMvcConfig` excludePathPatterns 放行，靠一次性 state 代替鉴权）→ `parseTraeCallback` 解析 query（refreshToken/userJwt/userInfo 形态全照 xdpool `parseTraeCallbackDetailed`，异常消息不含 query 内容）→ 个人版 Exchange（`api.trae.com.cn`，body 带 ClientID/ClientSecret:"-"）→ GetUserInfo 补 uid/昵称 → 落 personal 槽 → 返回「授权成功」HTML。
5. ~~TRAE 授权页对非 localhost 回调放行：已实测放行（2026-12-24）~~ **结论推翻（2026-12-24，重要）**：反编译 TRAE 授权页前端 bundle（`www.trae.cn` 首页加载的 chunk，solo 授权组件）确认——**solo 授权页挂载时硬编码校验 `auth_callback_url` 必须匹配 `^http://127\.0\.0\.1:(\d+)/authorize$`**（本地回环、固定路径、整串精确匹配，带 query 即失败），不匹配则**不发起任何登录/二维码请求**、直接渲染「登录失败 / 网络错误，请刷新页面重试」失败态（该文案只是失败态的通用兜底，与网络无关）。实测极简参数 / localhost 回调 / 完整参数 / 无回调四种组合**全部同样失败**，且页面全程只调 CheckLogin（探测登录态）。`redirect=1` 可绕过该校验，但那是 IDE 本地进程回传结果的确认页（直接显示假「登录成功」），不是登录入口。**产品语义**：TRAE 个人版（solo）浏览器授权只允许用户本机 IDE/CLI 进程接 `127.0.0.1` 回调（xdpool 正是此形态——本地 Node 进程监听 18080）；远程服务器**结构性不可能**成为该回调的接收方。→ **扫码登录通道废弃不可用**，`personal/login` 端点保留但必然失败；凭据获取走下述「storage.json 提取」或粘贴降级。另实测真机 TRAE IDE 3.4.33（client_id=ono9krqynydwx5，auth_from=trae）走 **PKCE 授权码流**（回调带 authCodeInfo.AuthCode + code_challenge S256，10 分钟有效、verifier 在 IDE 进程内存）——xdpool 对此明确「不支持该流程」（parseTraeCallbackDetailed 的 authCodeFlow 拒绝分支），服务端同样无解。
5a. **storage.json 提取通道（2026-12-25 新增，当前推荐路径）**：TRAE IDE CN（VS Code fork，D:\Program Files (x86)\Trae CN）把登录态存在 `%APPDATA%/Trae CN/User/globalStorage/storage.json` 的 `iCubeAuthInfo://icube.cloudide` 值里。**加密格式为 IDE 自有实现（非 DPAPI/系统级）**——逆向自安装目录 `resources/app/out/main.js` 的 byteCrypto 模块：`base64(header[6]||salt[32]||AES-128-CBC(PKCS7) 密文)`，header magic `116,99,5,16,0,0`（AES 变体）或 `18,57,32,32,2,3`（AES_PRIVATE 变体），明文=`SHA512(json)[64]||json`+PKCS7 padding（IDE 用 WebCrypto subtle.decrypt 解密——默认自动去 padding 后校验；首版误判 NoPadding 导致校验失败，已修正），key/iv=`SHA512(SHA512(salt)[64]||XOR表[64])` 切 16/16（两套 XOR 表常量照抄 byteCrypto.js，`TraeStorageDecryptService` 内置）。**解密明文实测结构**（顶层扁平）：`{token(JWT), refreshToken, expiredAt, refreshExpiredAt, tokenReleaseAt, userId, uidFusionInfo, host(https://api.trae.cn), userRegion, account{...}}`——refreshExpiredAt 实测至 2027-06（RT 长期有效）。**client 绑定（2026-12-25 实测重要）**：真 IDE 3.4.x 的 RT 绑定它自己的 `client_id=ono9krqynydwx5`（`TraeClient.CLIENT_ID_IDE34`），用旧伪造 IDE client（`en1oxy7wnw8j9n`）Exchange 报 `refresh token is not matched to the client`——故 `Credential`/payload 新增 `clientId` 字段：提取通道落槽记 `CLIENT_ID_IDE34`，`exchangePersonal`/`refresh(PERSONAL)` 一律优先用凭据内 clientId（空则回退 CLIENT_ID 兼容旧凭据）。**Java 实现 `TraeStorageDecryptService`**：`POST gateway/admin/trae/personal/extract`（仅管理员），body `{storageJson: storage.json 全文, directJwt?: boolean}`（兼容单行密文），解密→提取 token/refreshToken 落个人槽（与扫码回调同一落点），解密原文只在内存流转、不落盘不记日志（日志仅结果与密文长度）。**`directJwt`（2026-12-28 新增，U002 风控 workaround）**：12-25 实测同一账号 IDE 原始 token 走 agent v3 为 200，而 Exchange 轮换签发的 AT 走同端点为 403 4011 `access_rejected [U002]`——故提取端点支持 `directJwt:true` 跳过 Exchange 轮换、直接落 IDE 原始 token（同时保留 RT 供续期兜底），管理页提取框提供「JWT 直用」勾选。用户操作：文件管理器打开 `%APPDATA%\Trae CN\User\globalStorage\`，把 `storage.json` 内容粘进管理页即可。**注意 IDE 需已登录个人账号**（icube.cloudide 是个人版登录态；`iCubeHostInfo.consoleHost` 若为企业 console 则该 IDE 登录的是企业账号，cloudide 密文仍可解但 RT 按个人版 Exchange 可能失败）。

**设备指纹**：个人槽独立于企业槽；login/start 时先落盘（凭据前），re-login **复用绝不重新生成**（xdpool 每次登录重生成指纹的做法不采纳——换指纹 = token 绑设备 A、请求带设备 B 的风控风险）。

**路由（`TraeProvider.open()`）**：

- 双槽固定顺序 **企业 → 个人**，槽内候选链语义不变（prefetch 首帧照旧）。
- 槽间降级 kinds（`shouldFailover`）：`hard_credit` / `soft_rate` / `session_dead` / `not_found` / 无凭据（「请先在管理页粘贴凭据」文案匹配）。SERVER/CLIENT 不做槽间降级（换 provider 由网关做）。
- **个人槽失败绝不回试企业槽**（避免双倍延迟），链尾仍有其它 provider 兜底。
- `refreshTokenDead` **不再直接判死**：token 可能还活着，仍先试企业槽，失败才落个人槽。

**模型目录（`TraeCatalog`）**：live 拉取**个人版优先**（个人目录返回完整）→ 企业版 live → 企业内置表 `enterpriseFallback()`；**绝不合并**两个账号的目录（避免企业侧 not_found 模型挂链头却恒 404）。`catalogSource` 标 `personal-live` / `enterprise-live` / `enterprise-fallback`。

**回调 userJwt 的 RT 优先语义（2026-12-24 Task 5 变更）**：回调 userJwt 同时含 Token+RefreshToken 时，**RefreshToken 优先走个人版 Exchange**（换取长期可续凭据），Token 仅在无 RT 时兜底 JWT 直用——旧路径是 JWT 直用。粘贴降级（`exchangePersonalInput`）同语义：整段 URL 一律个人路径；裸 RT 先企业 Exchange、RT 失效类错误再个人 Exchange；裸 JWT 个人槽直用。

**agent v3 通道（2026-12-25 起，chat 主链路必读）**：2026-12-21 起 TRAE 上游对 `llm_utils_chat` 大面积判 4011 `access_rejected [U002]`（企业槽与新注册个人槽账号均中招，xdpool plugins#2204/#2409），同一 token 走 TRAE IDE 自己的 `POST https://api5-normal.mchost.guru/api/agent/v3/create_agent_task` 实测 200 并正常回答。`TraeProvider.openSlot` 因此**默认走 agent v3 通道**（`TraeAgentV3` + `TraeAgentV3Stream`，照 xdpool traeAgentV3 / @magpie-community/opencode-trae-auth 0.2.85 移植）：body 用 AES-256-GCM 封（BASE_KEY 前 8B 与随机 8B salt 异或，hex 作 X-Request-Pin；12B nonce；X-Requested-At Unix 秒作 AAD；body=base64(nonce||ct||tag)）；对话压成一段 user_input（flatten：system 另存 raw_rules、assistant tool_calls 内联标注、tool 结果折叠 Tool result 段；**最后一轮 user 带图片 → buildTask 返 null → 回退 llm_utils_chat 旧通道**让既有分类走降级）；工具折叠为单个 client MCP server（mcp_tool_name 必须是 map，列表 400）；config_name/model_name 用基础模型（-max 仅当目录有该独立条目才保留，否则剥——4001）；SSE 事件 thought/output/message=正文与思考增量、tool_call 分片按 id 聚合 + run_mcp 拆包（mergeArgs/unwrapCall）、turn_completion/done 收敛 finish、缺收敛或全无输出按错误抛。请求头照 0.2.85 traeAgentV3Headers 全表（TraeClient/TTNet UA、3.4.38 版本族、Windows 指纹、trace 三件套、Pin/At）。设备形状：15 位 device_id / 64 hex machine_id 原样用，旧形状只派生临时值绝不回写磁盘。**凭据 clientId 不参与 agent v3 鉴权**（AT 直接 Cloud-IDE-JWT 头）。

**签到与额度（2026-12-25 更新）**：`TraeCheckinJob` 双槽各签一次（企业槽现状保留）；个人槽受 `wxyd.trae.personal.enabled` 与凭据存在**双闸**，跳过记状态不报错；新增**个人版手动签到端点** `POST gateway/admin/trae/personal/checkin`（状态查询+领取幂等）。**额度**：个人版同走 `{UG_HOST}{ENT_USAGE_PATH}`（ide_user_ent_usage，2026-12-25 实测个人版可用，返回 新用户福利/每月登录赠送 资源包），但 headers 用 `checkinHeaders`（真 IDE 市场头形态——soloHeaders 的伪造 0.1.52 mac 指纹对个人版账号不适用）；`personalStatus` 带 `credits` 字段，`TraeProvider.accountRows()/usableAccountCount()` 把个人槽计入账号池（label `TRAE 个人版 · uid`，source `storage-extract`）。粘贴降级端点 `POST gateway/admin/trae/credential`（三种形态自动识别，个人版归个人槽）+ 独立个人版端点 `POST gateway/admin/trae/personal/credential`。

**配置项**：

| 配置 | 默认 | 说明 |
|------|------|------|
| `wxyd.trae.personal.enabled` | true | 个人槽总开关；false 时登录入口隐藏、路由/签到跳过个人槽 |
| `wxyd.trae.personal.callback-base-url` | （空） | 扫码登录回调基址；**留空禁用扫码登录**，仅粘贴降级可用。**必须含 `/api` 前缀**（如 `https://wxyd.us.ci/api`），漏了会导致回调 404 |

**前端**：PC「API 管理 → 积分自动化」TRAE tab 加个人版卡片（扫码登录按钮/状态/签到信息）；H5 `h5-modelmanage.js` 同步。

**管理端点（个人版新增，仅管理员，callback 除外）**：

| 端点 | 用途 |
|------|------|
| `POST gateway/admin/trae/personal/login` | 发起扫码登录，返回登录 URL（**已废弃不可用**——授权页硬编码仅允许 127.0.0.1 回调，见上第 5 条） |
| `GET gateway/admin/trae/personal/callback` | 浏览器回调（免管理员 Session，state 单次鉴权），换取并落盘个人版凭据（扫码废弃后实际不可达） |
| `POST gateway/admin/trae/personal/credential` | 粘贴降级（裸 RT/裸 JWT/回调整段 URL） |
| `POST gateway/admin/trae/personal/extract` | **storage.json 提取**（2026-12-25）：body `{storageJson}` = TRAE IDE 本机 storage.json 全文，服务端解密 iCubeAuthInfo 取 token 落个人槽，当前推荐 |
| `POST gateway/admin/trae/personal/checkin` | **个人版手动签到**（2026-12-25）：状态查询+领取幂等；定时 Job 9/19 点档外即时补签 |

status 接口（`GET gateway/admin/trae/status`）返回双槽结构：`{enterprise:{...现状}, personal:{enabled, signedIn, user, uid, expiresAtMs, usable, refreshable, refreshTokenDead, refreshError?, credits(2026-12-25 起，个人版实时查), checkin:{enabled, checkedIn, dailyCredit}}}` + 顶层兼容字段（含 `catalogSource`）。

### 端点与常量（`TraeClient`）

| 项 | 值 |
|------|------|
| agentHost（对话/模型目录） | `https://trae-api-cn.mchost.guru` |
| entHost（企业版换 token） | `https://console.enterprise.trae.cn` |
| oauthHost（个人版历史兼容） | `https://api.trae.com.cn` |
| ugHost（企业额度） | `https://api.trae.cn` |
| clientId（个人版历史兼容） | `en1oxy7wnw8j9n` |
| 对话 | `POST {agentHost}/api/agent/v3/llm_utils_chat`（SOLO SSE） |
| 模型目录 | `POST {agentHost}/api/ide/v1/batch_get_detail_param`（企业版恒空→内置表） |
| 换 token（企业版） | `POST {entHost}/cloudide/api/v3/trae/oauth/ExchangeToken`，body `{RefreshToken}` |
| 企业额度 | `POST {ugHost}/trae/api/v2/pay/ide_user_ent_usage`（`{require_usage:true,req_source:2}` + soloHeaders 鉴权），sum(资源包 credits_limit − used)；**资源包列表为空/无 quota 条目 = 不限量套餐，返回 -1**（2026-12-11 修：此前误判为 0「额度用完」，实际企业版不限量套餐返回空列表），失败/401 也返回 -1 缓存 10 分钟，前端显示「不限/额度未知」 |
| 鉴权头 | `Authorization: Cloud-IDE-JWT <token>` + X-Uid/X-App-Id/X-Ide-Version(0.1.52)/X-App-Version-Code(20260811)/X-Device-Type:macos/X-OS-Version/X-Device-Brand/Request-Traffic-Type:prod/X-Machine-Id/X-Device-Id（`TraeClient.soloHeaders` 整表） |

### 凭据形态识别（`TraeClient.exchangeFromInput`）

1. `http` 开头 → IDE 回调整段 URL：解析 query 里 `userJwt`（`{Token,RefreshToken,TokenExpireAt}`，
   取 Token 直用）/ `refreshToken` 参数 / `userInfo`（`UserID/Name/TenantID`，补 uid 昵称租户）；
2. `eyJ` 开头 → 裸 JWT 直用：exp 从 payload 解析，uid/租户从 `data.user_id`/`data.tob_tenant_id`；
3. 其它 → 企业版 Exchange（`{RefreshToken}`）轮换换取。

JWT 直用模式没有 refresh_token（`refreshable=false`，status 里可见）：token 到期前管理页
显示有效期，过期后需重新粘贴——**推荐粘回调整段 URL**（带 RefreshToken，可长期自续）。

### 关键行为

- **refresh_token 轮换必须 merge 回写**：ExchangeToken 响应带新 refresh_token（轮换，一次有效），
  刷新后 `TraeCredentialStore.save()` 整份覆盖落盘；只覆盖 access/refresh/expires，
  uid/nickname/enterprise/machine/device 保留（丢 refresh = 下次刷新死）。
- **machineId/deviceId 首次生成后永久复用**（存进凭据文件）——设备指纹漂移是上游风控信号，
  绝不轮换（与 xdpool「machine_id 登录后绝不变」约束一致）。**形状对齐 Trae CN 客户端**
  （xdpool #278，2026-12-12）：新登录生成 **64 hex machineId + 15 位首位非 0 数字 deviceId**
  （`randomDeviceId15()`）；旧形状（32hex/32hex）已存凭证**不原地改绑**（换 device_id 会让旧
  token 报 1001），由用户重新粘贴凭据自然换成新形状——`store()` merge 语义保留旧值即此意。
- **临期静默刷新**：access_token 剩余 <60s 时 `credential()` 内先刷新；刷新失败保留旧
  token 继续（可能还活着），HTTP 401/403 或响应无 Token 才置 `refreshTokenDead`。
- **判死链**：`refreshTokenDead=true` 后 `open()` 直接 `session_dead`（提示重新粘贴凭据），
  `usableAccountCount()=0`；管理页红字提示。对话路径 401/403 会先 `forceRefresh()` 重试
  一次（`refreshedOnce`，防刷新风暴）。
- **模型目录**：`batch_get_detail_param` 按 15 条通道白名单（`solo_agent` > `solo_work_lite`
  > … 顺序即优先级）合并同名模型（取 rank 最小）；过滤 `usage≠chat_completion` /
  `config_switch=false` / `is_invisible_to_user=true` / `is_custom_model=true`。
  live 缓存 10min、**空结果也缓存 30s**（未登录时每次列模型都打 HTTP 的 xdpool 教训）。
  **企业租户 live 恒空 → 退企业内置表** `enterpriseFallback()`（17 个模型，2026-12-11 补 glm-5.3-flash，channel=solo_agent，
  实测 glm-5.3 可通）；个人版兼容场景退 xdpool 17 条兜底表。
- **企业版无免费模型**：`TraeCatalog.freeIds()` 恒空——静默映射（开关关）不会把流量导到
  TRAE；目录里 creditsRate=0 的模型也不标免费，避免企业额度被当免费额度消耗。
- **Max 模式（1M 上下文）**：仅当目录条目 `display_config.max_mode===true` 才在请求体追加
  `model_auto_selection{strategy:"max"}` / `model_selection_strategy:"max"` / `mode_type:1` /
  `context_window_size` / `prompt_max_tokens:936000` / `max_tokens`——**未标记的模型绝不硬套**，
  上游会拒绝（xdpool「Never fabricate max limits」）。
- **SOLO 请求体转换**（`TraeProvider.buildBody`）：`function`=模型目录记录的通道、
  `config_name`/`model`=去前缀 id、`stream=true`；messages content 字符串→`[{type:"text",text}]`；
  assistant `tool_calls[].function`→`function_call`；`tools[].function.parameters` 对象→
  JSON 字符串；`tool_choice:"none"`→删 tool_choice+tools、`auto`/`required` 透传、
  `{type:"function"}`→函数名字符串；`max_tokens` clamp ≤64000。
- **SOLO SSE**（`TraeSseReader`）：`event:`/`data:` 行成对缓冲、**空行分发**；`output`
  →delta（response→content、reasoning_content、tool_calls 归一：function_call→function、
  删 namespace/partial_arguments）；`token_usage`→usage chunk；`done`→finish_reason
  （stop/length/tool_calls）；`error` 事件→分类异常。
- **错误分类**（照 xdpool `classifyTraeError`）：`1005`+plan / `4008` / quota 文案 →
  `hard_credit`；`4011` → `soft_rate`；HTTP 401/403 / login·token 失效·session 文案 →
  `session_dead`；404 → `not_found`；5xx → `server`；其它 4xx → `client`。
- **prefetch 首帧**：open 阶段读第一个事件，error 事件（套餐限额/配额/限流）在网关还没写
  响应头时就转成对应 kind，可换模型/换 provider；已出字后只能中断（与 Qoder 同语义）。
- **配置开关**：`wxyd.trae.enabled`（默认 true）；`wxyd.trae.checkin-enabled`（每日自动签到，默认 true，false 停用 TraeCheckinJob 调度）。

### 管理端点（`TraeAdminController`，仅管理员）

| 端点 | 用途 |
|------|------|
| `POST gateway/admin/trae/credential` | 粘贴凭据（body `{refreshToken}`，三种形态自动识别）→ 解析/Exchange+落盘，立即生效 |
| `GET gateway/admin/trae/status` | 登录态/uid/企业ID/额度/目录来源/refreshTokenDead |
| `POST gateway/admin/trae/models/refresh` | 清目录缓存重拉 |

前端：PC「API 管理 → 积分自动化」第三个 tab「TRAE 企业版」；H5「模型管理」同 tab。
**refresh_token 只经请求体进来，任何日志不落 token 值**（全局约束）。

### 4008 额度判定排查记录（2026-12-15/16，重要）

企业租户 439036672（旗舰版，ProductType 231，席位 380/400）credits 全部用尽后，网关持续
`4008 exceeded the quota` → `hard_credit`。但**同一账号在 TRAE 客户端里对话正常**，做了一轮
穷尽式对照排查，结论如下：

**已排除的变量**（每个都单独实测过，全部仍 4008）：

| 变量 | 实测 |
|------|------|
| 通道 `function` | `solo_agent` / `solo_work_lite` / `chat_v3` / `builder_v3` / `solo_coder` 全试 |
| 模型 | `glm-5.3-flash` / `glm-5.3-flashx` / `glm-5.4` / `Doubao-Seed-2.1-pro` / `Doubao_1_6` / `DeepSeek-V4-Pro-Official` / `kimi-k2.8-preview` / `minimax-m3` 全 4008（旧 token 时 glm-5.4/kimi-k3.1-pro 报过 `1005{plan:5}`，判定会随服务端状态波动） |
| 版本头 | 客户端真实 3.4.28 / IDE 1.107.1 / X-App-Version-Code=34028（文档旧值 20260811 已过时） |
| 设备指纹 | 抠客户端真实 machineId/devDeviceId 顶替仍 4008 |
| token 形态 | **IDE 回调原生 JWT（source=refresh_token，与客户端此刻持有的同一份）也 4008**——"原生放行、换发拒"假设被证伪 |
| 额度口径 | `ide_user_ent_usage` 三种 req_source 同读数：`free_utc202612` 500/500 + `monthly_bonus_202612` 500/500，全尽 |

**客户端侧事实**（日志抓证）：对话经 `chatFunction=solo_agent` + `DeepSeek-V4-Pro-Official`
真实成功（renderer.log 有 `code_block_show` 回复渲染），且 `payStatusSource=missing`——客户端
拿不到付费状态也不做限制；`notify_usage` 三池（cn_credits/ide_credits/work_credits）全 0。

**唯一未复现的差异（最终结论，2026-12-16 深挖后）**：客户端对话不走（或不只走）公开的
`llm_utils_chat` HTTP 端点。实证：

- harness.dll 字段链证实 `use_fast_request`/`request_seq`/`queue_id` 是**对话请求体字段**而非
  前置接口——已按字段链组合（`use_fast_request:true`+`request_seq` 等）实测，仍 4008；
- 客户端与字节海外接入段（45.124.79.x、47.76.x 等 :300 端口）维持**私有协议长连接**（aha
  tunnel，非 TLS HTTP），且本地 `127.0.0.1:6000` 有常驻 IPC；SOLO 主对话疑似经 tunnel 出网，
  服务端按 tunnel 会话（席位准入）判定，**不按 credits 池**——客户端 5 次对话全部成功渲染且
  包 consumed 始终 500 没动（零扣费）、零额度报错；
- 公开 HTTP 端点直发（同 token 同模型）恒 4008：判定在服务端会话/准入状态，**不在任何可
  模拟的请求头/体字段**（通道×模型×版本头×设备指纹×token 形态×请求体字段已全部穷尽排除）。

**网关结论（终审，2026-12-16）**：设备形状假设已证伪——用户在客户端退出重登，取回**全新
登录态**（新 RT `yrUm...`、新 JWT 至 12-30）+ 登录发起页携带的客户端原生参数（64 hex
machine_id、15 位数字 device_id `252224608215450`、x_app_version=3.4.33）完整落盘实测，
**仍恒 4008**。至此形状/版本/token/通道/模型/请求体字段全部穷尽排除，唯一剩余差异即
aha tunnel 私有长连接准入：企业旗舰版 tunnel 会话不按 credits 判定（客户端 5 次对话零
扣费零报错），公开 HTTP 端点对 credits 耗尽租户判死（4008）。`hard_credit` 分类与降级
链路正确；恢复路径：租户充值或 12-31 月度包刷新后网关零改动自动恢复。

**扩展桥方案（2026-12-16 探针实测，不可行）**：编写探针扩展（`tools/trae-probe-extension/`，
VSCode 兼容目录式安装）实测 Trae 客户端的扩展层 LLM 入口——`vscode.lm.selectChatModels()`
全部 filter 组合返回**空**（Trae 未把 glm/deepseek 等注册到 VSCode 标准 LM API，模型只存在
于其内建 icube AI 服务进程）；内建命令均为 UI 层（addToChat 等，需人工交互）；ai-agent
harness 的 ahaIpc（JSON-RPC）仅主进程可见，扩展进程无入口。**客户端内无可编程 LLM 旁路，
扩展桥方案终止**；透传只能走 tunnel 私有协议逆向（越界，不做）。探针已卸载（删
`~/.trae-cn/extensions/wxyd.trae-lm-probe-0.0.1/` 与 extensions.json 注册项即可）。

**每日签到领 credits（2026-12-16 实测有效，机制确认）**：`POST {ugHost}/trae/api/v2/ug/
checkin_credits/status|claim`（xdpool 同款，`traeCheckinHeaders` 完整头表：X-Market-Client-Id/
X-Market-User-Id(uid 派生 uuid)/X-Lscbd-Aid:787976/Vscode-Sessionid 等）。企业租户账号同样
启用（`enable:true`），**每日 +50 credits**（status 返回 credits=50）。实测 claim 成功后
余额 0→50，4008 随即解除（转为 4011 限流，为测试高频触发，稍后自动恢复）。**这是 credits
耗尽期的合法续命通道**——xdpool 有按账号的自动签到，wxyd 可照抄一个每日定时任务（照
WbGateway 积分自动化/批次任务模式）。签到头表派生算法：X-Market-User-Id=sha256("market:{uid}"
流式派生的 uuid v4 形态、Vscode-Sessionid=sha256("sess:{uid}") 64hex，见 xdpool pack.js
`deriveMarketUserId/deriveSessionId/seededStream`。

**凭据获取实操**（本次实测可行）：客户端退出登录 → 浏览器重登 → 登录成功后浏览器跳
`http://127.0.0.1:<port>/authorize?...&userJwt={...}&refreshToken=...&userInfo={...}`——
地址栏整段复制即为「回调整段 URL」形态，粘管理页即可（userJwt.Token 直用 14 天 + RefreshToken 自续）。
排查时换凭据须防 RT 轮换断链：任何一次手动 Exchange 都作废旧 RT，必须立即回写新 RT。

### 落地取舍（记录）

- 手动粘贴（选定）vs 浏览器授权（未做）：服务端接管 127.0.0.1 回调有安全/部署复杂度，
  QoderDeviceLoginService 模式可复用，结构留了口子。
- 单账号（选定）vs 账号池（未做）：企业版额度大，先跑通；多账号轮换照 WbAccountPool
  模式扩展即可。

---

## 九、错误脱敏

`WbGatewayChatService.sanitize()` —— 任何应答里的 `workbuddy`、`qoder-cn`、`trae(-cn)?`
一律替换为「模型服务」，客户端看不到上游厂商信息。kind → 对外 HTTP 状态映射在
`WbUpstreamException:28-34`（402/429/401/502/400）。

---

## 十、一张图总结路由决策

```
请求进来（带 key + model）
  │
  ├─ Key 绑定了模型且与请求不符 ────────────► 400 model_mismatch
  │
  ▼
switchOn = key.model_override ?? 全局 model_switch
  │
  ├─ 开（用户自选）:
  │     请求模型在目录 → chain = [请求模型]            （模型免费，不追加）
  │                      chain = [请求模型, +免费兜底链] （模型计量，按 free_priority）
  │     请求模型不在目录 → chain = 免费模型链（不再回退默认付费模型；无免费模型则 503）
  │     免费模型都失败 → 末尾追加兜底模型 chain（fallback_models，付费，按配置顺序）
  │     候选 provider = 链上任意模型有货的通道（按链上位置排序），链尾兜底才接得到
  │
  └─ 关（静默映射）:
        请求模型本身免费 → chain = [该模型]，直接跑
        否则 → chain = 全部 provider 免费模型（free_priority 跨 provider 排序）
        全网无免费模型 → 503 报错（绝不静默用付费模型）
        响应 model 字段回写用户视角名，映射不可见
        追加所有其它 provider 兜底（各自用自己的免费模型；无免费模型不参与）
  │
  ▼
candidates = candidates(链头) 按「免费>到期早>账号多>积分多」排序
  │
  ▼
逐个 provider 尝试（展示链 → 该 provider 原生链）
  ├─ WorkBuddy: 账号池 pick → 失败换号/刷新/冷却 → 换候选模型
  ├─ Qoder:     prefetch 首帧 → 失败换模型；免费日额度尽只屏蔽免费模型（付费模型照常）
  └─ TRAE:      prefetch 首帧 → hard_credit/soft_rate 换模型；401 先刷新一次重试；
                refresh_token 判死 → session_dead（需管理页重新粘贴）
  │
  ├─ 全部失败 ──► 按 kind 映射 HTTP 状态（402/429/401/502）+ sanitize 后返回
  └─ 成功 ──► SSE 流按入站协议输出，同时记录 usage（wb_gateway_usage，保留 7 天；
              请求/应答明细不入库，存 /apps/shareFile/gateway/{id}.json）
```

---

## 十一、改动本模块时的检查清单

新增/修改 provider：

- [ ] 实现 `UpstreamProvider` 全部抽象方法，注册为 `@Component`（`@Order` 决定默认排序）
- [ ] 确认 `modelPrefix()` / `owns()` 语义：带前缀则不参与同名合并
- [ ] `open()` 内部完成自己的凭据轮换与链内重试，kind 分类要准确
      （误分类会导致网关提前放弃重试）
- [ ] 流式失败若发生在**已开始出字之后**，只能中断、不能换路由
- [ ] 管理页诊断：实现 `status()` 与 `accountRows()`

改候选链 / 开关语义：

- [ ] 同时考虑开关开与关两条路径
- [ ] 开关开、但请求模型不在目录时：只允许免费模型兜底，**不得回退默认付费模型**
      （否则客户端写个不存在的名字就会被付费模型静默应答）
- [ ] 静默模式下 `publicModel` 必须回写用户视角名
- [ ] 检查 `allowModelFallback` 的传参（`!switchOn`）
- [ ] 同步更新本文第三节/第四节与第九节决策图

改账号池：

- [ ] 冷却时长改动需评估对可用性的影响（见第六节表格）
- [ ] `pick()` 必须能优雅抛出 `IllegalStateException`（由 provider 转成链推进）

改用量记录：

- [ ] `wb_gateway_usage` 只存元数据 + `account`（账号/来源）；请求/应答明细
      写 `/apps/shareFile/gateway/{id}.json`（`WbGatewayChatService.saveDetailFile`），
      DB 的 `request_data`/`response_data` 旧列仅为存量回退，新记录不写
- [ ] 新 provider 的 `ProviderStream.account()` 要返回可读的账号/来源
      （WorkBuddy=池账号 label，Qoder=凭据来源 config/device/desktop）
- [ ] 流式与非流式的 `recordUsage` 均记 `stream.usedModel()`（真实上游模型），
      不要回写 `publicModel`——对外响应才回写用户视角名
- [ ] 详情接口 `gateway/admin/usage/detail`：文件优先，DB 旧列回退

---

## 十二、已知注意点

1. **余额排序是近实时**：`resolve()` 与 `candidates()` 共用 `publicCatalog()` 60s TTL，
   provider 账号/额度各自 10 分钟缓存。刚用完积分可能要等一个 TTL 才会在排序里体现。
2. **静默映射时用户完全无感**：响应里的 `model` 字段回写 `publicModel`（用户视角）。
   `usage` 表的 `usedModel` 自 2026-10-23 起改记**真实上游模型**（`stream.usedModel()`，
   流式与非流式一致），调用明细页「实际模型」列即真实路由结果，无需再翻日志。
   此前版本记录的是 `publicModel`，导致管理员误以为用户真的用上了请求的模型。
3. `WbGatewayChatService.defaultOrFirst()` 是**死代码**，无调用方，清理时可删。
4. 对外错误信息一律过 `sanitize()`，禁止把上游厂商名/域名透传给客户端。
5. **前端拉取管理配置必须 `cache: false`**：`gateway/admin/config`、`gateway/admin/keys`
   承载开关/override 状态，`$.getJSON` 默认缓存会导致「保存后刷新回旧值」（2026-10-23 修复，
   `gateway.js` / `h5-modelmanage.js`）；新增管理员读接口时沿用此约定。

---

## 十三、账号失效的「浏览器重登」可行性（2026-10-23 研究结论）

**需求**：账号判死（登录态失效）后，不用开桌面 App，在管理页点按钮 → 浏览器完成登录 → 账号恢复。

### WorkBuddy / CodeBuddy：**可行（优先实现）**——channel-pack 的 buddy-oauth 协议

xdpool README「插件不替你登录 WorkBuddy」指的是**它自己的账号池卡片**；但 vendored
的 `vendor/channel-pack/pack.js`（`src/buddy-oauth.ts`）里有完整的**浏览器登录协议**，
登录后的账号经 `pack-accounts.ts` 桥接进同一个池，凭据结构与 wxyd 的
`WbPoolCredential` 同构。CodeBuddy 国内版与 WorkBuddy 国际版**同一套协议**，
只换 endpoint / UA / productCode（国内版与 CodeBuddy 共用端点与积分）：

```
1. POST {endpoint}/v2/plugin/auth/state?platform=ide        ← 请求头 X-Domain + X-No-Authorization/No-User-Id/
   → data: { state, authUrl }                                  No-Enterprise-Id/No-Department-Info 均 true + 产品 UA
2. 浏览器打开 authUrl（腾讯 SSO 扫码页；可附加 loginSessionId=<uuid>）
3. GET {endpoint}/v2/plugin/auth/token?state=...            ← 1s 间隔轮询，5min 超时
   code=11217 → 未就绪，continue；200+data → access_token/refreshToken/
   expiresAt/expiresIn/refreshExpiresAt/domain
4. GET {endpoint}/v2/plugin/login/account?state=...         ← Bearer <accessToken>，同样轮询
   code=12151 → 未就绪；data → uid/nickname/enterpriseId/type
5. 组装凭据（buildCredential）：access_token/refresh_token/expires_at/user_id/
   enterprise_id/nickname/domain —— 字段与 WbPoolCredential 一一对应
6. 过期时间解析顺序：expiresAt 绝对值(秒/毫秒/ISO) → expiresIn 相对秒（基于 JWT iat 或 now）
```

**产品常量**（`CODEBUDDY` / `WORKBUDDY`，pack.js 34297/34452）：

| | CodeBuddy 国内版 | WorkBuddy 国际版 |
|---|---|---|
| endpoint / apiDomain | `copilot.tencent.com` | `www.workbuddy.ai` |
| productCode | `codebuddy` | `workbuddy` |
| User-Agent | `CodeBuddyIDE/1.106.1` | `WorkBuddy/5.5.2 WorkBuddy AI/5.5.2 CLI/5.5.2`（国内系模型用 `WorkBuddy/5.5.2 WorkBuddy/5.5.2 CLI/5.5.2`） |
| refresh 端点 | `/v2/plugin/auth/token/refresh`（同 wxyd 现有 `refreshAccount`） | 同左 |

**落地要点**：
- 登录成功后把凭据写入池 store（`data/wb-pool/accounts.json` 已有双向合并 +
  saveStore 机制），live 文件优先级更高——桌面重登时自然覆盖；判死账号同 uid 重登
  会因「fresher」胜出并清冷却（`WbAccountPool.scan()` 的合并语义已支持）；
- 判死账号重登后 uid 不变 → `accountId` 不变 → 直接复活；如果上游换 uid（新账号），
  池里新增一行、旧行 7 天后过期出池；
- state 是本次登录的凭证，**不落日志**；轮询接口要在 open 阶段消费（wxyd 现有
  「预读首帧」模式同理——登录流程与对话流不同，这里本来就是 open 阶段完成）。

**已实现（2026-10-23）**：`WbBrowserLoginService` + 管理端点
`gateway/admin/browser-login/start|poll|cancel`（仅管理员）+ PC「账号池」页签 /
H5「账号池」卡片里的「🌐 扫码/网页登录」按钮。行为：

1. `start`（product=`buddy` 国内 / `workbuddy` 国际）：调上游 auth/state，返回
   `{sessionId, authUrl}`，前端引导管理员浏览器打开扫码页；
2. 前端每 2s 调 `poll`：服务端按阶段推进——先轮询 auth/token（业务码 11217=未就绪，
   继续等待），拿到 token 后再轮询 login/account（业务码 12151=未就绪）；
3. 授权完成 → `buildCredential` 组装凭据（expiresAt 绝对值(秒/毫秒/ISO) →
   expiresIn 相对秒 → JWT exp 兜底）→ **`WbAccountPool.inject()`** 注入池：
   同 uid 重登顶掉旧凭据并清全部冷却（判死账号复活），新 uid 入池为新账号，
   立即持久化到 store；
4. 会话 TTL 5 分钟，内存态；`status` 取值 pending / authorized / failed；
   sessionId/state/token 均不落日志；
5. 后续令牌刷新复用现有 `WbWorkBuddyClient.refreshAccount`
   （同一 `/v2/plugin/auth/token/refresh` 协议），桌面重登时 live 文件凭据按
   freshness 自然覆盖浏览器登录凭据（`sourcePath=browser-login`）。

### Qoder（国内版 qoder-cn）：**可行，等 WorkBuddy 做完再做**

`dsh-connect-qoder` 仓库实现了完整的 **device login** 协议
（`package/lib/index.js` 6022-6520 行 `src/host/device-login.ts`，纯协议层无依赖）：

1. 本地生成 PKCE（RFC 7636 S256，verifier 43~128 位）+ nonce + machineID(UUID)；
2. 引导用户打开 `{authBase}/device/selectAccounts?challenge=...&client_id=...`
   （CN 区 `https://qoder.cn`，clientId=`732aef47-9cf2-46a2-95fe-4cebb5d0d1fa`，
   clientMetadata: client_type=5 / business_product=cli / business_type=agent）；
3. 轮询 `{openApiBase}/api/v1/deviceToken/poll`（CN 区 `openapi.qoder.com.cn`，
   **注意 poll 打在 openApiBase 而非 authBase**）；**404 = 待授权**（正常轮询态，非错误）；
4. 授权成功 payload 里拿 `token/refresh_token/user_id/user_name/email/expires_at`；
5. 后续刷新走 `/api/v1/deviceToken/refresh`，**必须带 machineID**（poll 信封不含它，
   machineID 是本地要记住的）；rotation 要与原凭据 merge 而非替换（refresh 响应不带
   user_id，丢 uid 会导致 COSY 签名 403 Signature invalid）；
6. 拿到的 token 与桌面登录**完全等价**：COSY 签名就是
   `Bearer COSY.<payload>.<sig>`（`authHeaders`，1601-1633 行），签名输入
   `{uid, security_oauth_token, name, email}` + RSA 加密 aesKey + md5——
   device login 的 payload 字段齐备，可直接喂给 `QoderClient.authHeaders()`。

参考流程实现（`device-login-flow.ts`，8902-9040 行）：内存 session 按 region 键控、
TTL 5 分钟、前端每 2s 轮询一次「单次 poll」接口——wxyd 可照此模式做
`start → (前端轮询) poll → authorized` 三个端点，凭据落库/落文件交给现有
`QoderClient.credential()` 链路（需加一个「自持凭据」来源，优先级高于桌面文件）。

### 落地建议（Qoder 部分）

**已实现（2026-10-23）**：`QoderDeviceLoginService` + 端点
`gateway/admin/qoder/device-login/start|poll|cancel`（仅管理员，挂在
QoderAdminController）+ PC 自动化页签 Qoder 卡片 / H5 同卡片的
「🌐 扫码/网页登录」按钮。行为：

1. `start`：本地生成 PKCE（S256，verifier 43..128，66 字符字母表 byte%66 取样）
   + nonce + machineID，授权链接
   `{https://qoder.cn}/device/selectAccounts?challenge&challenge_method=S256&nonce&machine_id&client_id&client_metadata`，
   前端引导管理员浏览器打开选账号授权；
2. 前端每 2s 调 `poll`：服务端 GET
   `{https://openapi.qoder.com.cn}/api/v1/deviceToken/poll?nonce&verifier&challenge_method`
   —— **poll 打在 openApiBase**；404 / 2xx 无 token = pending（健康轮询态）；
3. 授权成功 → payload（token/refresh_token/expires_at/user_id/user_name/email，
   字段为拼写 LIST，时间三种形态：epoch ms / epoch s / ISO，1e12 阈值判单位）→
   原子写 `data/qoder/device-auth.json`（含 machineId）；
4. `QoderClient.credential()` 读取优先级 **config > device > desktop**；device 凭据
   临期（<60s）自动走 `/api/v1/deviceToken/refresh`（body 带 refresh_token +
   machine_id），**rotation 逐字段 merge 而非替换**——响应不带 user_id，丢 uid 会
   403 Signature invalid；machineId 一并写入 `Cosy-Machineid` 头；
5. 会话 TTL 5 分钟，内存态；status 取值 pending / authorized / failed；
   **verifier 是 PKCE 秘密、poll URL 含 verifier，均不落日志**。

### 落地建议（Qoder 原始方案，已被上面实现覆盖）

- 新增 `QoderDeviceLoginService`：start/poll/cancel 三个接口 + 内存 session（TTL 5min）；
- 授权成功后把 device 凭据持久化（如 `data/qoder/device-auth.json`，含 machineID），
  `QoderClient.credential()` 读取顺序：device 凭据 > 桌面 auth.v1.dat；
- 管理页（PC/H5）Qoder 卡片加「扫码/网页登录」按钮 → 弹二维码或跳转链接 →
  轮询至 authorized → 刷新状态；
- PKCE verifier 属于秘密，**绝不落日志**（协议层注释反复强调 poll URL 带 verifier）。

---

## 十四、成长计划「事件链」补分（2026-10-23，xdpool 移植）

### 背景与结论

成长计划任务中心新增一批**客户端评分任务**（打开应用/创建画布/用五个模板/召唤专家…）。
它们看似只能真人操作，但**评分器不看客户端，只看事件流**：以正确的指纹重放同样的事件链即计分。
移植自 dsh-workbuddy-xdpool 的 `scheduler.ts sendEventChains` / `task-events.ts`，
每条链均对线上实测过（见 xdpool 注释里的实测记录）。

### 硬约束（违反 = 200 收下但静默丢弃，最难排查）

1. **指纹族=通道**，发错通道等于没发：
   - `Buddy_App*` / `create_canvas` / `automation_1` / `RichMeow_Chat` / `playbook_prompt`
     / `template_5` / `Hp_Appearance` / `skill_1` / expert 家族 → **desktop 指纹**，
     `chatBase + /v2/report`（桌面 UA，`X-Product: SaaS`）；
   - `Library_read` → **只认 web 指纹**：`https://www.workbuddy.cn/v2/report` +
     `x-client-platform: web` + 浏览器 UA（`WbGrowthClient.reportWebEvent`）。
2. **desktop 指纹字段整表携带**（`desktopFingerprint`），machineId/sessionId 由 uid 派生
   （`sha256(salt+":"+uid)` 前 36 位）——同账号同机器，每次随机反而是异常信号。
3. **skill/expert 类必须挂真实会话**：`openConversation` 先打一条真 `/v2/chat/completions`
   （SSE，只扫前 1MB 提取服务端 `"id":"(cmb-)?[32位hex]"`），本地编造的 requestId 不计分。
4. **skill_1** 还要求 `chat_message_response.finishReason = 'tool_calls'`（技能被当工具加载）。
5. **expert_5/Expert_team_use_3**：召唤事件只是曝光、use 事件单独发也不计分；只有
   「召唤三事件 → 真实 X-Expert-Id 会话 → expert_actual_use」整链算数；且**背靠背使用被合并
   计一**，链间必须隔 `EXPERT_GAP_MS=6s`，只补 `target-current` 缺口。
6. **Expert_lighthouse**：同 expert 流程，但 use 事件必须 `mode:'LOCAL'`、`type:''`、`cost:0`。
7. **template_5** 计 distinct `template_used`，5 条不同模板（id 无所谓，上游不校验存在性）。
8. **Hp_Appearance**：事件不够，须先 `POST /v2/user-asset/appearance/set`（PATCH 皮肤）
   再报 `appearance_skin_apply`（source=settings_close），等 2s。

### 调度接入

`WbCreditAutomationService` 新增 **`events`** job（默认 10/11 点档，`KINDS` 顺序在 `tasks` 之前）：
对每账号 `listTasks` → 码在 `EVENT_CHAIN_CODES` 且未锁定未达标 → 构造链并发送
（`sendChainsFor` switch）→ 发过则睡 `EVENT_SCORE_WAIT_MS=9s` 等评分落地，
**同轮随后跑的 `tasks` job 领取批次即可当场收奖**。单链失败只记录不中断。

**jump_url 的 deeplink 可能整体 URL 编码**（2026-10-26 实测坑）：同一任务码
`expert_use_maidehao`，早前 `jump_url` 是裸 `workbuddy://experts?expertId=ex_XXX`，
后改为 `https://www.workbuddy.cn/work/launch/?deeplink=workbuddy%3A%2F%2Fexperts%3F
expertId%3Dex_XXX&buddy_type=workbuddy`——`expertIdFromJumpUrl` 解析前必须先 URL 解码，
否则正则静默不命中、链一条不发且无报错（当时靠「专家任务」决策日志定位）。

**定向专家类（2026-10-23 实测补充；2026-10-26 改为 deeplink 通配）**：`WorkBuddy_Valorant` / `expert_use_*`
这类「体验某专家」任务，其专家 id **不在市场列表里**（翻 140 条无果），而是编码在
任务行 `jump_url` 的 deeplink（`expertId=ex_XXX`）中。`runEvents` 不再按任务码枚举
（上游按专家随意命名，如电商运营/抖音策略师/海报设计师，码不可预知）：**任务码不在
`EVENT_CHAIN_CODES` 时回退检查 `jump_url` 是否带 `expertId` deeplink，带则走
`sendFixedExpertChain`（召唤 → 真实 X-Expert-Id 会话 → 使用事件）**，不进市场列表择取。
新上的定向专家任务无需改码，events 轮次自动覆盖；已实测 5 个任务同日全部点亮并领奖（+300c +25e）。

**令牌临期刷新**：任务端点不走网关 chat 路径的 `acquireAccount` 临期刷新，曾导致
`tasks` 全程 `HTTP 401 非 JSON 响应`。`eligibleAccounts` 现按 xdpool `ensureFresh`
补齐：`expiresAtMs` 临期（<60s）且有 refreshToken 时先 `refreshAccount` 再入列，
刷新失败仍用旧令牌尝试（可能仍 401，但下次窗口会重试刷新）。

**参与账号＝正常状态账号**：`eligibleAccounts()` 只纳入同时满足四条的账号——
CN 域名、管理员启用（`enabled`）、未判死（`credentialDeadUntilMs` 已过）、
无账号级冷却（`cooldownUntilMs` 已过）。非正常状态账号**完全不参与**自动化：
对冷却/判死号打成长接口只会收获 401/429，既浪费配额又污染失败记录
（网关侧同理：`pick()` 也只从可用账号里选）。执行明细首行会写
「⏭ 跳过 N 个非正常状态账号」，避免看起来像凭空少跑了账号。

**进度字段嵌套回退**：上游任务行的进度在嵌套 `progress:{current,target}`（部分任务
顶层 `current/target` 恒 0），`runTasks`/`runEvents`/`sendExpertChains` 统一经
`progressOf()` 读取（顶层缺失回退嵌套，照 xdpool `parseTask`）——否则达标任务
永远判不出可领。

### 节奏伪装（2026-12-08，xdpool 457f68d 同步）

**为什么**：固定 800ms 账号间隔 + 精确整点触发本身就是风控机器签名。xdpool 实测
2026-11-27：三轮自动化以恒定 800ms 节奏跑完全部账号后 59 分钟内，27/38 个国内账号的
refresh token 被 idsvc 集中吊销——恒定间隔 + 整点起点 + 每小时重复，是教科书式的
自动化特征。被识别的代价是账号风控 403 → 冷却 6h 需申诉。

**两个改动**（业务逻辑、请求形状、job 顺序都不变）：

1. **间隔加抖动** `WbCreditAutomationService.pacedDelay(baseMs)`：
   `基础间隔 + [0, 6s) 均匀抖动`。基础账号间隔 800→6000ms（xdpool 默认同值）；
   适用位点：账号间、tasks 领奖间、streak 兑换/抽奖间、事件链循环间、专家召唤后——
   全部照 xdpool main 对应位点。**协议要求的固定间隔不参与抖动**：
   `EVENT_SCORE_WAIT_MS`（评分落地 9s）、`EXPERT_GAP_MS`（合并计分间隔 6s）、
   外观链 2s 保持原值。
2. **整点内确定性分钟偏移** `slotMinuteOffset(slot)`：定时档位不再整点 0 分触发，
   延后 `FNV-1a("日期T小时") mod 46` 分钟（0~45，span=45）。偏移**从槽位字符串派生
   而非每次随机**：同一槽位每次算出同一分钟，重启/重复 tick/手动执行都不会提前
   触发双花当日档位。**同小时各任务共享同一偏移**（不按 kind 再混盐）——保证
   KINDS 顺序里 11 点档 events 先于 tasks 的「当场收奖」链不变。wxyd 的 tick 本就只扫
   当前小时（`lastRunDate` 当天幂等），无跨小时补跑语义，与 xdpool「过点槽位立即补跑」
   天然等价。

**应急开关**：`wxyd.wbgateway.automation-legacy-pacing=true`（application.yml 默认 false）
还原旧固定间隔（各处封顶 800ms、关闭抖动；整点偏移不受此开关影响——xdpool 用环境变量
逐项调节的做法在 wxyd 收敛为一个布尔开关）。日志行会带偏移量：
`[WBAUTO] 定时执行 tasks（11 点档，偏移 +18 分钟）`。

**检查清单补充**：改事件链 sleep 间隔时先分清「调度间隔」（走 `pacedDelay`，可抖）
与「协议间隔」（评分等待/合并计分/外观 2s，抖了就破坏计分语义）；新增 sleep 位点
对照 xdpool main 的 scheduler.ts 同位置取齐。

### 端点速查（新增部分）

| 端点 | 用途 |
|------|------|
| `{chatBase}/v2/report` | desktop 指纹事件批量上报（body=事件数组，逐条 merge 指纹） |
| `https://www.workbuddy.cn/v2/report` | web 指纹事件（`x-client-platform: web`，body=单事件数组） |
| `{chatBase}/v2/user-asset/appearance/set` | 应用外观皮肤（`{kind:'theme', resource_key}`） |
| `{chatBase}/portal/operation-platform/market/expert/list` | 专家市场（评分器校验 expert id 真实存在，编造不计分） |
| `{chatBase}/v2/chat/completions`（`X-Expert-Id` 头） | 真实会话（取服务端 id；答案内容无关） |

### 检查清单：改事件链

- [ ] 新增任务码先确认其指纹族（web 任务用 desktop 通道发=白报），加进 `EVENT_CHAIN_CODES`
- [ ] 新链的事件形状照真实客户端抓包整表搬运，不要精简字段
- [ ] expert 家族改动必须考虑间隔（合并计分）与真实会话 id
- [ ] 改完用单个账号手动「立即执行 events」验证任务进度回读（`current` 上涨）再提交

## 十五、工具透传（function calling 与 web_search）

网关对 `tools` 的处理是**双通道**：

- **function 工具**：入站把 OpenAI `{type:"function",function:{name,description,parameters}}` 转成 Anthropic `{name,description,input_schema}`（`openAiInboundToAnthropic`）；出站 `toOpenAIRequest` 再还原成上游 OpenAI `{type:"function",function:{...}}`。assistant 的 `tool_calls` ↔ `tool_use`、`role:"tool"` ↔ `tool_result` 双向透传，**端到端支持 function calling**——非流式响应里能拿到 `choices[0].message.tool_calls`（`combine`/`toOpenAiResponse` 在 `hasToolUse()` 时输出）。
- **服务端内置工具（如 `web_search`）**：入站遇到非 function 的工具对象不做转换，原样存入内部字段 `_wb_raw_tools`；出站 `toOpenAIRequest` 追加回 `tools` 数组，**原样透传给上游**。

### 约束与取舍

- `_wb_raw_tools` 仅是网关内部的搬运字段，`toOpenAIRequest` 会构造新对象，不会泄漏到其它输出。
- web_search 是否生效**完全取决于上游**（WorkBuddy/Qoder）是否认这个工具；网关只负责透传、不保证上游支持——上游不支持则该工具被忽略，不影响同请求里的其它 function 工具。
- 默认不启用：只有调用方显式传入 `{"type":"web_search","web_search":{"enable":true}}` 时才会出现在请求里（如 `DayInfoAgentService` 的 `enable-ai-search`）。

### 检查清单：改工具转换

- [ ] function 工具的 `input_schema` 缺省要用 `defaultSchema()` 兜底，不要透传非法 schema
- [ ] 改 `tools` 相关逻辑时确认 `_wb_raw_tools` 仍能随 `internal` 传到 `toOpenAIRequest`
- [ ] 本条与事件链/成长上报无关，勿混改
