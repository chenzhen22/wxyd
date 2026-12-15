# 批次任务每天 8 点触发金融日报生成 — 设计（小改动）

日期：2026-12-15 · 状态：待确认

## 意图 / Why

金融日报生成（`DayInfoAgentService`）自带 `@Scheduled` cron（默认 08:00），但：
1. 服务若在触发点后才启动（如今天 08:33 启动），当天日报静默漏掉，无补偿。
2. 批次任务页面看不到智能体的运行情况，也没有执行日志可查。

把「每天 8 点生成日报」落成一条批次任务（cron + 脚本），即获得批次任务已有的
可观测性：状态、耗时、日志（`data/batch-task/<taskCode>.log`）、手动重跑。

## 目标 / 非目标

- **目标**：批次任务新增一条任务，cron `0 0 8 * * ?`，脚本触发日报生成（异步，立即返回）。
- **非目标**：不改批次任务执行模型（仍是脚本）、不动智能体本身的 `@Scheduled`（两者可共存，由智能体 `running` CAS 保证互斥，重复触发返回「上一轮仍在运行，忽略」）。
- **反目标**：不在脚本里放管理员账密。

## 方案（选定：1 — 内部触发接口 + 批次任务 curl）

新增免登录触发接口，批次任务脚本用 curl 调它：

- **接口**：`POST /common/dayinfo/agent/trigger`（`DayInfoController`，`/common/**` 不在
  AuthInterceptor 清单，天然免登录，与既有 `common/dayinfo` 推送入口同模式）。
- **鉴权**：固定令牌，`X-Trigger-Token` 头 vs `env.properties` 的
  `wxyd.dayinfo.agent.trigger-token`（未配置 = 禁用该接口，403）。常量时间比较，复用
  `DayInfoService.constantTimeEquals` 思路。
- **动作**：校验令牌后调 `dayInfoAgentService.trigger(true)`，返回触发文案（含
  「未启用 / 未配置 key / 已启动 / 上一轮仍在运行」），HTTP 均为 200，由日志判成败。
- **批次任务数据**（insert `batch_task`，`wxyd.sql` 同款字段）：
  - name=金融日报生成，plan=`0 0 8 * * ?`，enabled=1，exec_mode=serial，timeout=600
  - work_dir=`/tmp`，script=`curl -sS -X POST -H "X-Trigger-Token: ${WXYD_DAYINFO_TOKEN}" http://127.0.0.1:8090/api/common/dayinfo/agent/trigger`
  - 令牌经脚本注入而非明文落库：脚本由 `BatchTaskService` 以 `/bin/bash -lc` 执行，
    token 从 jar 同目录 `env.properties` 读取（脚本里 `source` 后取值），避免 DB 泄露即泄 token。
- **同步文档**：`docs/dayinfo-agent.md` 补触发方式一节 + 代码版本号。

## 备选（已否）

- **方案 2**：仅靠智能体自带 cron。零代码，但错过触发点静默漏报、页面不可见。
- **方案 3**：批次任务支持内置任务类型直调 Service。改动面大，收益不匹配。

## 留给实现者

- insert 语句按 `BatchTaskMapper.insert` 字段对齐；`next_run_time` 由 apply/insert 初始化逻辑算出（直接调用 `BatchTaskService.create` 或手写 SQL 时需带上）。
- 禁用方式：`wxyd.dayinfo.agent.trigger-token` 留空即接口禁用（403 文案提示未配置）。
