# TRAE 企业版接入模型网关（手动粘贴凭据）— 设计稿

日期：2026-12-03　|　状态：待确认
关联：xdpool `vendor/channel-pack/pack.js`（trae*.ts，协议唯一参照）；`docs/wbgateway-routing.md`

## 意图与背景

模型网关已接 WorkBuddy（账号池）与 Qoder（单账号）。用户已在 xdpool 接入 TRAE 个人版，
现希望小泽助手接入 **TRAE 企业版**（宿主机已登录企业版 Trae CN）。经确认选择**方案 2：
管理页手动粘贴 refresh_token**，wxyd 自行 Exchange 换 token + 后续静默刷新。不做浏览器
授权流程（后续可再加，QoderDeviceLoginService 模式可复用）。

企业版与个人版协议层同构（同一端点/签名头），差异在凭据带 enterprise_id、额度走企业
资源包（`ide_user_ent_usage`）。协议层无需区分——凭据决定一切。

## 协议要点（xdpool trae*.ts 整表搬运）

| 环节 | 端点 / 要点 |
|------|------|
| 换 token | `POST https://api.trae.com.cn/cloudide/api/v3/trae/oauth/ExchangeToken`，body `{ClientID:"en1oxy7wnw8j9n", RefreshToken, ClientSecret:"-", UserID:""}` |
| 用户信息 | 同 host `/cloudide/api/v3/trae/GetUserInfo`（uid/EnterpriseID/脱敏手机邮箱） |
| 刷新 | 同 ExchangeToken；**RefreshToken 轮换**，响应带新 refresh_token 必须 merge 回写（丢它=下次刷新死） |
| 模型目录 | `POST https://trae-api-cn.mchost.guru/api/ide/v1/batch_get_detail_param`，按通道优先级（solo_agent > solo_work_lite > …）合并去重，过滤 isHidden/isCustomModel/usage!=chat_completion |
| 对话 | `POST https://trae-api-cn.mchost.guru/api/agent/v3/llm_utils_chat`，**SOLO SSE**：`event: output{response,reasoning_content,tool_calls} / token_usage / done{finish_reason} / error{code,message}` |
| 鉴权头 | `Authorization: Cloud-IDE-JWT <token>` + X-Uid / X-App-Id(6eefa01c-…) / X-Ide-Version(0.1.52) / X-App-Version-Code(20260811) / X-Device-Type:macos / X-OS-Version / X-Device-Brand / Request-Traffic-Type:prod / X-Machine-Id / X-Device-Id |
| 请求体 | OpenAI 体 + `function:<通道>`（模型目录记录各自通道）+ `config_name` + `stream:true`；messages content 字符串→`[{type:"text",text}]`；tool_calls.function→function_call；tools.parameters JSON 字符串化；tool_choice none→删 tools |
| 余额 | `POST https://api.trae.cn/trae/api/v2/pay/ide_user_ent_usage`（`{require_usage:true,req_source:2}`），`user_entitlement_pack_list[].entitlement_base_info.quota.credits_limit - usage.credits_amount`，expire_time 秒 |
| 错误分类 | `"code":1005`+plan=hard_credit；4008/quota=hard_credit；4011=soft_rate；401=session_dead；404=not_found；5xx=server；其它 4xx=client |
| Max 模式 | 目录 `display_config.max_mode===true` 的模型请求体追加 `model_auto_selection{strategy:"max"}/model_selection_strategy/max/context_window_size/prompt_max_tokens/max_tokens`；**未标记绝不硬套** |
| 输出 clamp | max_tokens 上限 64000 |

## 目标 / 非目标

**目标**
- 新 provider `trae-cn`，模型前缀 `trae:`，与 WorkBuddy/Qoder 并存进同一网关路由、合并目录
- 管理页粘贴 refresh_token → Exchange → 落盘 `data/trae/credential.json`（at-rest 密钥加密，复用 WbAtRestKeyService）
- 过期前静默刷新（rotation merge）；refresh_token 判死 → status 显示「需重新粘贴」
- 额度显示（企业资源包 remaining/expire）；用量/明细照常记（account=「手动凭据」）
- 错误脱敏：`trae` 加入 sanitize 列表
- PC 网关页 + H5 模型管理页 TRAE 卡片：粘贴凭据、状态/额度、启停

**非目标**
- 不做多账号池、不做签到（企业版无个人积分签到逻辑）、不做浏览器授权登录
- 不做 xdpool 的 machine_id 轮换、事件链补分

## 方案取舍

- **方案 1 浏览器授权**（未选）：体验好但 wxyd 服务端需接管 127.0.0.1 回调（挂公网回调端点有安全问题），实现量大；本次不做，结构上留口子。
- **方案 2 手动粘贴**（选定）：refresh_token 可从 Trae 桌面端或 xdpool 登录流程取得，粘贴一次即长期自刷新；换号需重新粘贴（可接受）。
- ~~方案 3 读桌面凭据~~：Windows 凭据管理器 DPAPI，服务端不可取。

## 改动清单

| 文件 | 内容 |
|------|------|
| `wbgateway/trae/TraeClient.java` | HTTP 客户端：Exchange/刷新（rotation merge）、GetUserInfo、模型目录（缓存 10min + 30s 空结果缓存）、ent_usage 余额；凭据读写 `data/trae/credential.json` |
| `wbgateway/trae/TraeSseReader.java` | SOLO SSE → OpenAI chunk（output/token_usage/done/error 事件；error 1005/4008/4011 分类） |
| `wbgateway/trae/TraeProvider.java` | 实现 UpstreamProvider（@Order(30)）：open() 候选链内推进（链尾换模型）、prefetch 首帧暴露错误、额度用尽软跳过 |
| `wbgateway/trae/TraeAdminController.java` | `gateway/admin/trae/credential`（POST 粘贴+GET 状态）、`/models`（手动刷新目录）、`/usage`；仅管理员 |
| `WbGatewayChatService.sanitize()` | 加 `trae` |
| PC `gateway.js`/H5 `h5-modelmanage.js` | TRAE 卡片 |
| `docs/wbgateway-routing.md` | 新章节 + 源码地图 + 检查清单（CLAUDE.md 强制约束） |

## 关键行为决策（builder 需知）

1. **凭据不粘 access_token，只粘 refresh_token**：粘贴后立即 Exchange 拿 access+新 refresh+过期时间+GetUserInfo 补 uid/enterprise_id；refresh_token 过期/判死需重贴。
2. **刷新互斥**：单账号刷新加锁，401 时 provider 内先刷新重试一次再判死（对齐 WorkBuddy 语义）。
3. **catalog 通道**：batch_get_detail_param 的 function_configs 按白名单优先级取首个通道的条目，模型记录 `{id, name, channel, contextWindow, maxOutputTokens, maxMode, reasoningConfig}`；目录拉取失败用 xdpool 28 条兜底表。
4. **SSE**：`event:`/`data:` 成对缓冲，空行分发；output.response→content 增量、reasoning_content→reasoning、tool_calls 归一（function_call→function，删 namespace/partial_arguments）。
5. **token_usage→OpenAI usage chunk**；done.finish_reason 映射 stop/length/tool_calls。
6. **prefetch**：open 阶段读第一帧，error 帧（1005/4008/4011）转对应 kind 异常——网关未写响应头即可换模型/换 provider。

## 验证

- 宿主机编译（用户执行）：`mvn -pl app -am clean package -DskipTests`
- 手动：粘贴 refresh_token → status 显示 uid/enterprise/额度 → 模型列表含 trae: 前缀 → 用 key 发一条 OpenAI/Anthropic 请求走通流式 → 故意贴过期 token 看判死提示。
