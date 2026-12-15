# 金融日报内置智能体（dayinfo agent）

> 代码版本：V4.0 分支，2026-12-15（新增免登录令牌触发接口 `common/dayinfo/agent/trigger`，
> 并播种批次任务 `dayinfoAgent` 每天 08:00 触发生成；TASK_PROMPT 重写：报告排版对齐 WorkBuddy 客户端版四分区表格结构、
> 记忆读取前置到第 1 步、记忆新增价格锚点与增量去重基线、金额严禁编造）。

> 定位：把原先外置 Python（`D:\GIT\aiAgent`）的「检索 → 生成 → 加密回推」整条链路，
> 内聚进本工程，用**内置模型网关**驱动、**直写数据库**。核心目标：**提升报告质量与相关性**。

## 一、为什么重做

原 Python 方案能跑，但：

- 依赖外置 `aiAgent` 目录 + `.venv` + 直连智谱 GLM 的**外部 Key**，跨机迁移、额度与可用性都不受本工程控制；
- 由 `batch_task`（`bash -lc .venv/bin/python agent.py`）触发，是 Linux 命令，Windows/容器环境不一致；
- 生成结果经 SM2/SM4 加密 **回推** `common/dayinfo.do`——同机同库却绕了一圈网络与加解密；
- 报告质量不稳定：检索噪声大、失败被写成「无新增」、排版随机。

Java 版把这些问题一次收敛：**自包含、无外部 Key、直连直写、提示词与检索口径固化**。

## 二、架构与数据流

```
@Scheduled(每天08:00) / 管理员手动 / 批次任务 dayinfoAgent(每天08:00, 令牌接口)
        │
        ▼
DayInfoAgentService.trigger()   ← 单线程互斥，异步执行
        │
        ▼
生成循环（tool-use loop，最多 max-turns 轮）
   ├─ chat() → 内置网关 POST /openai/v1/chat/completions（OpenAI 协议，function calling）
   ├─ 模型返回 tool_calls → 本地执行 → 结果回灌（role:tool）
   └─ 直到模型给出最终文本 或 发布完成
        │
        ▼
publish_report 工具 → DayInfoService.ingest()  ← 同进程直接 upsert day_info
        │
        ▼
既有 DayInfoService.notifyJob()（每10分钟）→ 8-22 点窗口内推送订阅者
```

**数据源**（`DayInfoAgentTools`）：

- `tender_search`：直抓招标网 `s.zhaobiao.cn`（jsoup 解析 `tr.datatr`），返回带**发布日期/地区/频道**的公告；
  关键词精确短语匹配，`match=title` 为标题命中、`match=mentions` 为正文提及。**这是硬数据源，不可被通用搜索替代。**
- `search_web`：Bing HTML 优先、DuckDuckGo 兜底，用于补充新闻背景。
- （可选）上游服务端联网检索 `web_search`：`enable-ai-search=true` 时经网关透传给上游，作新闻背景补充；**依赖上游支持，需先实测**。

## 三、关键类

| 类 | 职责 |
|----|------|
| `com.cyz.dayinfo.agent.DayInfoAgentService` | 智能体主循环、工具分发、记忆、发布、运行状态；`@Scheduled` 与 `trigger()` 入口 |
| `com.cyz.dayinfo.agent.DayInfoAgentTools` | 招标网直抓 `tenderSearch`、网页检索 `webSearch`（okhttp + jsoup） |
| `com.cyz.controller.DayInfoController` | 新增 `POST dayinfo/agent/run`、`GET dayinfo/agent/status`（仅管理员） |
| `com.cyz.service.DayInfoService#ingest` | 供智能体同进程直写入库（复用 push 的 upsert 语义，不做加解密） |

工具集（暴露给模型）：`read_memory`、`write_memory`、`tender_search`、`search_web`、`publish_report`。
网关侧 function calling 与 `web_search` 透传细节见 [wbgateway-routing.md](wbgateway-routing.md#十五工具透传function-calling-与-web_search)。

## 四、配置项

| 配置 | 默认 | 说明 |
|------|------|------|
| `wxyd.dayinfo.agent.enabled` | `false` | 总开关；关闭时定时不触发、手动也被拒 |
| `wxyd.dayinfo.agent.cron` | `0 0 8 * * ?` | 定时表达式 |
| `wxyd.dayinfo.agent.gateway-key` | 空 | **必填**。内部网关 Key，须为**管理员属主**（长期有效，不受每日停用影响） |
| `wxyd.dayinfo.agent.gateway-url` | 空 | 留空自动用 `http://127.0.0.1:{server.port}{context-path}` |
| `wxyd.dayinfo.agent.model` | 空 | 留空跟随网关 Key 的系统默认（推荐免费模型） |
| `wxyd.dayinfo.agent.max-turns` | `24` | 工具调用最大轮数 |
| `wxyd.dayinfo.agent.timeout-sec` | `180` | 单次模型调用超时 |
| `wxyd.dayinfo.agent.search-days` | `7` | 招标检索默认回溯天数 |
| `wxyd.dayinfo.agent.enable-ai-search` | `false` | 透传上游服务端联网检索 `web_search` |
| `wxyd.dayinfo.agent.memory-file` | `data/dayinfo-agent/memory.md` | 跨次运行记忆 |
| `wxyd.dayinfo.agent.report-dir` | `data/dayinfo-agent/reports` | 报告留档目录 |
| `wxyd.dayinfo.agent.trigger-token` | 空 | 批次任务/外部脚本免登录触发令牌（`POST /api/common/dayinfo/agent/trigger`，请求头 `X-Trigger-Token`）；留空=接口禁用 |

### 启用步骤

1. 在页面「模型网关」用**管理员**账号创建一个 Key（建议绑定「跟随系统」，长期有效），复制明文。
2. 把明文填到 `env.properties` 的 `wxyd.dayinfo.agent.gateway-key`，并设 `enabled=true`。
3. 重启后 `GET /api/dayinfo/agent/status` 应显示 `keyConfigured=true`。

## 五、运行与观测

- **定时**：每天 08:00（可配）。触发后立即在**自身单线程池**执行，不占用共享调度器（`pool-size=2`），避免饿死雷达/巡检任务。
- **手动**：`POST /api/dayinfo/agent/run`（管理员）→ 返回「已启动」；随后 `GET /api/dayinfo/agent/status` 查看 `running / lastOk / lastMessage / lastReportDate / lastDurationMs`。
- **批次任务**：内置任务 `dayinfoAgent`（cron `0 0 8 * * ?`），脚本从 jar 内 `env.properties` 读取
  `wxyd.dayinfo.agent.trigger-token` 后 curl `POST /api/common/dayinfo/agent/trigger`（请求头 `X-Trigger-Token`，
  token 留空=接口禁用）→ `DayInfoController.agentTrigger` → `trigger(true)`。批次任务页面可见执行状态/日志/耗时，
  且错过触发点（如服务晚于 08:00 启动）可在页面手动重跑；播种见 `sql/V35__dayinfo_agent_trigger.sql`。
- **互斥**：`running` 为 `AtomicBoolean`，同一时刻只允许一轮；未启用或未配 Key 会被直接拒绝并给出原因。
- **留档**：完整版与简洁版 `.md` 落到 `report-dir`，便于复核与排错。

## 六、相比 Python 版的质量提升

1. **提示词收紧 + 排版固化**：报告结构对齐 WorkBuddy 客户端版——`# 金融日报 YYYY-MM-DD` + `**本期判断：**`（①②③ 编号，与数据获取结果强一致）+ 四个固定 `###` 子分区表格（表头 `| 日期 | 公告 | 类型 |`）+ `**解读：**` + 「二、项目进展跟踪（基线延续）」+「三、易诚互动」+「四、行业观察」+ 固定信息来源行；简洁版固定 `# 金融日报 YYYY-MM-DD（简洁版）` 开头、分两个加粗分区逐条 `- ` 列出（约 200 字）。每条公告含「发布日期 + 机构 + 标题 + 要点」；`match=title` 优先、`mentions` 需复核；**检索失败必须如实标注「检索不可用」，严禁写成「无新增」**（原版最容易被诟病的失真点）；金额取不到就如实不写，严禁编造。
2. **检索口径固化**：关键词精确短语匹配 + 相关性闸门（银行/农商/农信/金融/易诚互动）+ 标题尾标清洗
   （去掉 `(xxx相关在信息中)`，否则尾标里的「银行」会污染命中判断）+ 日期倒序 + 标题命中置顶。
3. **跨次记忆**：`read_memory/write_memory` 让模型记住上次发布内容与价格锚点，做增量对比与去重（「已确认事实存档」「竞对价格锚点」「报过即不再作主条目」是每次执行的增量基线）；记忆读取前置到流程第 1 步。
4. **协议稳健**：兼容 GLM 把 `function.name` 折叠为 `"tool"` 的情况——参数里自带 `tool_name`，并可按参数键兜底推断。

## 七、运维与排错

| 现象 | 排查 |
|------|------|
| 状态 `未配置网关 Key` | `gateway-key` 为空 |
| 状态 `失败：模型网关 HTTP 401/403` | Key 非管理员属主（被每日停用）或已删除；重建一个管理员 Key |
| 状态 `失败：模型网关 HTTP 4xx` 且开了 `enable-ai-search` | 上游不认 `web_search` 工具 → 关掉该开关再试 |
| 运行成功但日报「检索不可用」 | 招标网反爬/网络问题；`tender_search` 返回 `ok=false`，属预期降级（不伪造「无新增」） |
| 想临时验证链路 | 管理员调 `POST /api/dayinfo/agent/run`，看 `status` 与 `report-dir` 落盘文件 |

## 八、检查清单：改本模块

- [ ] 改提示词工作流时，同步本文件「六、质量提升」的口径描述
- [ ] 改工具体系（增删 `TOOL_SCHEMAS_JSON`）时，同步 `dispatch()` 的 switch 与「工具调用协议」提示
- [ ] 改网关工具转换（`_wb_raw_tools`）时，同步 [wbgateway-routing.md](wbgateway-routing.md)
- [ ] 保持「同进程直写库」，不要退回 SM2/SM4 加密回推
