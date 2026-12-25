# TRAE 个人版接入（双槽位热备 + 浏览器扫码登录）设计

日期：2026-12-24
状态：已获批准（对话中确认方案 B + 浏览器登录）
参考实现：xdpool `vendor/channel-pack`（trae-product.ts / trae-auth.ts / trae.ts / trae-errors.ts），本地 `/apps/GIT/dsh-workbuddy-xdpool`

## 一、意图与为什么

wxyd 的 TRAE 通道目前只有企业版单账号（`trae/` 包）。企业租户 439036672 的 credits 耗尽后
公开 HTTP 端点恒 4008（aha tunnel 准入问题，见 `docs/wbgateway-routing.md` 第八节排查记录），
通道全死、只能等月度包刷新。个人版账号手机号注册即有免费额度、每日签到 +50 credits——
接进来做企业版的热备通道，企业 4008 期间对话自动落到个人版。

登录方式用**浏览器扫码登录**（管理页生成登录 URL → TRAE 授权页扫码/手机号登录 →
回调打回 wxyd 端点 → 自动换取凭据），不用粘贴。

## 二、目标 / 非目标 / 反目标

**目标**
1. 个人版单账号接入，与企业版并存于同一 provider `trae-cn`，双凭据槽位。
2. 对话路由：企业版不可用（无凭据 / session_dead / hard_credit 4008）时自动落个人版；个人版不可用时反之。任一可用即通。
3. 浏览器扫码登录：管理页「个人版扫码登录」按钮 → 新标签页授权 → 回调自动完成换取落盘。
4. 凭据体系照 xdpool：个人版 Exchange（`api.trae.com.cn`，带 ClientID/ClientSecret:"-"）、
   RT 轮换 merge 回写、临期静默刷新。
5. 每日签到 Job 双账号各自签到（+50 credits）；个人版模型目录 live 拉取正常返回（不同于企业版恒空）。
6. 个人版有免费额度概念 → `TraeCatalog` 个人版模型的 freeIds 语义按「个人版账号当前槽位在线」给出（见决策 6）。

**非目标**
- 多账号池（个人版也单账号，照企业版）。
- 企业版也改浏览器登录（企业版粘贴入口保持现状）。
- 透传企业版 aha tunnel 私有协议（已终审不做）。

**反目标**
- 凭据/token 值出现在任何日志（全局约束，含回调端点入参日志脱敏）。
- 个人版凭据覆盖企业版凭据（双槽位必须物理隔离文件）。
- 设备指纹轮换（machineId/deviceId 首次生成后永久固定，风控约束）。

## 三、约束

- Java 8 / Spring Boot 2.7 单模块 `app`；协议层（SOLO SSE、`TraeProvider.buildBody`、`TraeSseReader`、错误分类）完全复用。
- 登录 URL 参数表照 xdpool `buildTraeLoginURL`（login_version/auth_from=solo/login_channel=native_ide/client_id/auth_callback_url/machine_id/device_id/x_* 头参数/login_trace_id=machineId+deviceId 末 16 位）。
- **TRAE 授权页是否接受非 localhost 回调域名未经实测**——回调可能被拒。粘贴降级入口必须保留。
- 回调 URL query 携带 refreshToken/userJwt：一次性 state 防重放（10 分钟），换取成功即消费；日志脱敏。
- 文档同步约束：`docs/wbgateway-routing.md` 第八节须随代码同 commit 更新。

## 四、备选方案（已议定）

- **A. 同一凭据文件单槽位按 accountType 区分**——粘贴/登录互相顶掉另一版凭据，否决。
- **B. 双槽位并存、同通道内按可用性择优（选定）**——企业 4008 期个人版做热备，符合上月痛点；TraeClient 双状态改动可控。
- **C. 独立 provider `trae-personal`**——协议同源纯属重复，否决。

登录方式：
- **回调打回 wxyd 端点（选定）**——`auth_callback_url` 填 wxyd 公网可达地址；需实测 TRAE 是否放行非 localhost。
- xdpool 式本机起浏览器 + 127.0.0.1:18080 回调——服务器部署形态不成立，否决。
- 纯粘贴——用户明确不要，仅留作降级。

## 五、已定决策

1. **双槽位**：企业 `data/trae/credential.json`（现状不动），个人 `data/trae/credential-personal.json`。
2. **TraeClient 双状态**：企业现有 `cached/refreshTokenDead/lastRefreshError/cachedUsage` 字段改为 per-slot 结构（`PersonalState` 内聚或抽 `SlotState`），公共方法加 slot 参数或拆 `credential(Slot)` / `credentialPersonal()`。企业版对外行为零变化。
3. **粘贴识别个人版 RT（已定，builder 问题 3）**：`isPersonalRt()` 现硬编码 false。改为：粘贴输入先按企业版 Exchange 试，报 30021/RT 失效类错误再按个人版 Exchange（带 ClientID）试一次；成功即记入个人版槽。**降级粘贴可用的全部形态**：裸 RT、裸 JWT、回调整段 URL（`ingestCallbackUrl` 现在只走企业 Exchange，需加同样的企业失败→个人重试）；个人版换取成功后统一调 GetUserInfo 补昵称/手机号（与回调流一致）。
4. **浏览器登录**：
   - **回调基址（已定，builder 问题 1）**：`env.properties` 新增 `wxyd.trae.personal.callback-base-url`（照 `wxyd.github.redirect-uri` 模式：留空即禁用扫码登录，只留粘贴降级）。登录 start 用它拼 `auth_callback_url = {base}/api/gateway/admin/trae/personal/callback`。不从请求 Host 动态推导（反代/双栈易拼错）。
   - `POST gateway/admin/trae/personal/login/start` → 校验 base-url 已配置 → 生成一次性 state + 复用/首次生成个人版槽设备指纹（见决策 11）→ 返回登录 URL（管理页新标签页打开）。
   - `GET gateway/admin/trae/personal/callback`（**免管理员 Session**——浏览器新标签页无 Session cookie 也可用？不：**必须带 state 校验**，state 即一次性授权凭证，代替 Session。回调解析 query（userJwt/refreshToken/userInfo/authCode 形态全照 xdpool `parseTraeCallbackDetailed`，含 latin1 mojibake 修复）→ 个人版 Exchange → GetUserInfo 补昵称/手机号 → 落盘 → 返回简单 HTML「授权成功，可关闭此页」。state 存内存，10 分钟过期，单次消费。
   - `login_channel=native_ide`、`auth_from=solo`、consoleHost=`https://www.trae.cn`（xdpool TRAE consoleHost）。
5. **对话路由（已定，builder 问题 2）**：`TraeProvider.open()` 先试企业槽，失败且 kind ∈ {hard_credit, session_dead, no_credential, soft_rate, not_found} → 试个人槽（同样 prefetch 首帧语义）。soft_rate 也降级（热备目的就在此）；not_found 也降级（目录以个人版为准，可能存在企业侧没有的模型）；`refreshTokenDead` 但 token 还活着 → 仍先试企业槽，失败才落个人槽。个人槽失败不回试企业槽（避免双倍延迟）——链尾仍有其它 provider 兜底。
6. **免费模型语义**：个人版免费额度属于账号而非模型。做法：`TraeCatalog.freeIds()` 仍恒空（目录是双账号共享的，不能把个人版额度标成模型免费）；企业槽+个人槽双活时 TRAE 通道在静默映射下参与兜底链的方式不变。**个人版的「免费」体现为额度续命，不进 free_priority 排序**（保持企业版决策一致性，避免额度被静默映射消耗超预期）。
7. **模型目录**：live 拉取用「任一可用槽」的凭据（优先个人版——其目录返回完整；企业版恒空）。兜底顺序：live 空 → 企业内置表（现状）；个人版 live 失败不影响企业槽目录缓存。xdpool 个人版通道白名单与 wxyd `TraeCatalog.CHANNELS` 已一致，不需要动。
8. **签到**：`TraeCheckinJob` 扩展为双槽各签一次（企业槽现状保留；个人槽 checkinHeaders 照 xdpool，uid 派生 market uuid / sessionId）。个人槽 RT 失效时签到跳过并记状态。
9. **额度展示**：status 返回双槽结构 `{enterprise:{...现状}, personal:{signedIn, uid, user, refreshable, refreshTokenDead, expiresAt, credits(签到 status 查询), catalog}}`。
10. **降级**：`wxyd.trae.personal.enabled`（默认 true）单独开关个人槽，false 时登录入口隐藏、路由跳过个人槽。
11. **设备指纹与登录（已定，builder 问题 4）**：登录 start 时**复用个人槽已存指纹**；没有才生成，并在凭据到手**之前**立即落盘（指纹先存进 `credential-personal.json` 的 machineId/deviceId 字段，凭据字段后补）——绝不在 re-login 时重新生成（xdpool 每次登录重新生成指纹的做法不采纳，wxyd 场景 re-login 换指纹 = token 绑设备 A、请求带设备 B，4011/1001 风险）。
12. **credits 展示（已定，builder 问题 5）**：个人槽 status 展示签到 status 接口返回的余额类字段（具体字段名以 xdpool parse 逻辑为准，builder 对照定）；企业版 `ide_user_ent_usage` 端点对个人槽直接跳过（不探测）。
13. **目录（已定，builder 问题 6）**：live 拉取个人版优先、企业版兜底，**绝不合并**两个账号的目录（单槽目录，避免企业侧 not_found 模型出现在链头却始终 404 的混乱）。

## 六、留给 builder 的

- `TraeClient` 拆槽位的具体类结构（SlotState 内聚 vs 两套字段）自行判断，原则：企业版路径 diff 最小。
- 回调 HTML 页与登录 URL 返回格式照现有 Result 约定。
- 回调端点放行配置（AuthInterceptor 白名单机制现有 `InterceptorConfig` 如何放行 `/gateway/admin/trae/personal/callback`）——照现有免登端点模式。
- 签到 status 余额字段名对照 xdpool parse 逻辑确定。
- 管理页前端：PC「API 管理 → 积分自动化」TRAE tab 加个人版卡片（扫码登录按钮/状态/签到信息），H5 同步。
- 实测记录：TRAE 授权页对 `auth_callback_url` 非 localhost 是否放行——上线首验，结果回写 `docs/wbgateway-routing.md`。

## 七、验收

1. 管理页点扫码登录 → TRAE 授权页登录 → 回调自动落盘个人版凭据 → status 显示个人版 signedIn/uid/credits。
2. 企业槽凭据删除或 RT 判死时，`trae:glm-5.3` 等模型对话自动走个人槽成功。
3. 个人槽临期自动刷新 + RT 轮换回写（两次刷新间隔 >1 次对话可观察 refresh_token 变化）。
4. 每日签到 Job 个人槽 +50 credits（status 可见）。
5. 全程日志无 token 值。
6. `mvn -pl app -am clean package -DskipTests` 通过。
