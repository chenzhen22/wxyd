# TRAE 每日自动签到 — 设计（小改动）

日期：2026-12-16 · 状态：待确认

## 意图

TRAE 通道 credits 耗尽即 4008 判死（企业租户无免费模型、无额外池）。实测发现企业账号
每日可签到领 **+50 credits**（`POST api.trae.cn/trae/api/v2/ug/checkin_credits/status|claim`，
xdpool 同款头表），claim 后 4008 立即解除。把「每日自动签到」做进 wxyd，credits 不足时
由签到续命，恢复 TRAE 通道可用性。

## 方案

**新建 `wbgateway/trae/TraeCheckinJob.java`**（照 `QoderCheckinJob` 模式，不并入
`WbCreditAutomationService`——那是 WorkBuddy 账号池的多账号七类 job，TRAE 是单账号、
单一动作，独立组件更贴合）：

- **调度**：`@Scheduled(cron)` 每天 09:0x 与 19:0x 各一次（照 Qoder 双时段补跑语义：
  白天未开机/失败晚上补）。**照节奏伪装纪律**：分钟偏移照 `WbCreditAutomationService
  .slotMinuteOffset("trae-checkin")` 派生确定性偏移（不整点触发）——写死 cron 到
  `0 12 9,19 * * ?` 这类由 slotMinuteOffset 算出的固定分钟，代码内注释偏移来源。
- **动作**：`TraeClient` 新增 `checkinStatus()` / `checkinClaim()` 两方法（soloHeaders 头
  之外补 `traeCheckinHeaders` 派生头：X-Market-User-Id/Vscode-Sessionid 由 uid 派生，
  算法照 xdpool `deriveMarketUserId/deriveSessionId/seededStream`——sha256 流式，Java
  复刻）。
- **幂等**：status 先查 `checked_in`，已签直接跳过；claim 返回 code!=0 记日志不强求。
- **开关**：`wxyd.trae.checkin-enabled`（application.yml，默认 true）。
- **观测**：日志 `[TRAE] 每日签到：xxx`；结果（今日已签/领取额/连签天数）挂到
  `TraeAdminController.status()` 展示。
- **文档**：`docs/wbgateway-routing.md` 第八节补 TraeCheckinJob 行 + 配置项。

## 非目标

- 不做多账号（TRAE 单账号语义不变）；
- 不做 extra_credits 任务链（status 显示 extra_credits=100 是活动奖励，未探明领取路径）；
- 不改 TRAE 对话链路。

## Qoder 签到不了的原因（排查结论，顺带）

非代码 bug：上游 `campaigns` 当前只有两个 `VIEW_DETAILS` 活动（Flova 视频挑战推广），
**没有 `CLAIM_BENEFIT` 每日签到轮次**——`QoderClient.parseCampaigns` 过滤逻辑正确，
上游没开活动就无活动可领。同时该账号 credits 池 `total=0 / isQuotaExceeded=true`
（免费额度耗尽且无活动补充），模型目录刷新 0 个与额度 0 一致。等上游重开签到活动
后既有 `QoderCheckinJob` 会自动恢复领取。
