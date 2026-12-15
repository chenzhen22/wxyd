# 批次任务每天 8 点触发金融日报生成 — 实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) checkbox syntax for tracking.

**Goal:** 新增免登录令牌触发的日报生成接口，并播种一条 cron `0 0 8 * * ?` 的批次任务每天 08:00 curl 调它。

**Architecture:** `DayInfoController` 增加 `POST common/dayinfo/agent/trigger`（`/common/**` 天然在 AuthInterceptor 清单外），令牌取 `env.properties` 的 `wxyd.dayinfo.agent.trigger-token`（空=接口禁用）。`DataInitializer.ensureBatchTaskTable` 增加播种 `dayinfoAgent` 任务；`sql/V35__dayinfo_agent_trigger.sql` 为手工执行备份。

**Tech Stack:** Spring Boot 2.7.18 / Java 8 / MyBatis / fastjson2

**Spec:** `docs/superpowers/specs/2026-12-15-dayinfo-batch-trigger-design.md`

## Global Constraints

- Java 8 语法（无 var、无 List.of）。
- 统一响应 `com.cyz.pojo.Result`；错误码沿用 `000015`（参数/鉴权失败）模式，参照同类 `common/dayinfo` push 实现（DayInfoController.java:35-64）。
- 本仓库无测试目录（`app/src/test` 不存在），验证方式为构建 + 对运行实例 curl 实测。
- **编译在宿主机执行**（WSL 内编译太慢）：实现者写完代码后把 `mvn -pl app -am clean package -DskipTests` 命令交给用户执行，`/apps/project/wxyd/start.sh` 重启后再做接口实测。
- 文档同步强制：`docs/dayinfo-agent.md` 必须与代码同 commit 更新（含代码版本标注行）。
- 不得在 DB/脚本里明文落任何管理员账密或新增 secret；token 只存在于 jar 内 env.properties。

## Review Focus

- token 未配置（`trigger-token` 为空）→ 接口必须拒绝并返回可读提示，不得放行。
- token 错误 → 同样拒绝；比较须常量时间（照 `DayInfoService.constantTimeEquals` 模式，DayInfoService.java:205）。
- 智能体未启用 / 未配 gateway-key / 上一轮运行中 → 接口返回 200 + `trigger()` 的原文案，不吞不转义。
- 批次任务脚本的 curl 失败（服务未起）→ 日志有 curl 报错、任务状态 fail，脚本带 `set -e` 语义（单命令天然如此，exit≠0）。
- 双轨触发重叠（`@Scheduled` 08:00 与批次任务 08:00 同点）→ `DayInfoAgentService.running` CAS 互斥，后到方返回「上一轮仍在运行」；不得产生两份日报。

---

### Task 1: 触发接口 + token 配置

**Files:**
- Modify: `app/src/main/java/com/cyz/controller/DayInfoController.java`（在 `push` 方法后新增端点）
- Modify: `app/src/main/resources/env.properties.example`（`wxyd.dayinfo.agent.search-days=7` 之后加一行）

**Interfaces:**
- Consumes: `DayInfoAgentService.trigger(boolean): String`（返回人类可读触发文案）
- Produces: `POST /api/common/dayinfo/agent/trigger`，请求头 `X-Trigger-Token`；响应 `Result`，body=触发文案

- [ ] **Step 1: 在 `DayInfoController` 添加字段与端点**

```java
    /** 批次任务触发的固定令牌（wxyd.dayinfo.agent.trigger-token）；留空=接口禁用 */
    @org.springframework.beans.factory.annotation.Value("${wxyd.dayinfo.agent.trigger-token:}")
    private String agentTriggerToken;

    /**
     * 批次任务/外部脚本触发生成（免登录，固定令牌）：POST /common/dayinfo/agent/trigger。
     * 与 common/dayinfo 推送入口同模式（不实现 CommController、不在拦截清单），但鉴权用
     * 共享密钥而非 SM2/SM4——只触发智能体，不携带数据，无需加解密。token 留空=禁用。
     */
    @PostMapping("common/dayinfo/agent/trigger")
    public Result agentTrigger(@RequestHeader(value = "X-Trigger-Token", required = false) String token) {
        Result result = Result.getInstance();
        if (agentTriggerToken == null || agentTriggerToken.trim().isEmpty()) {
            result.setErrorMsg("未配置触发令牌（wxyd.dayinfo.agent.trigger-token），接口禁用");
            result.setErrorCode("000015");
            return result;
        }
        if (token == null || !constantTimeEquals(agentTriggerToken.trim(), token.trim())) {
            log.warn("[DAYINFO] 触发拒绝：令牌不匹配");
            result.setErrorMsg("令牌不匹配");
            result.setErrorCode("000015");
            return result;
        }
        result.setBody(dayInfoAgentService.trigger(true));
        return result;
    }

    private static boolean constantTimeEquals(String a, String b) {
        return java.security.MessageDigest.isEqual(
                a.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                b.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
```

（类已有 `@Slf4j` 与 `dayInfoAgentService` 注入，直接用；import 风格跟文件现状，可把全限定名提为顶部 import。）

- [ ] **Step 2: env.properties.example 增加配置行**

在 `wxyd.dayinfo.agent.search-days=7` 后追加：

```
# 可选：批次任务/外部脚本免登录触发生成的固定令牌（POST /api/common/dayinfo/agent/trigger，
# 请求头 X-Trigger-Token）；留空=接口禁用。示例值请换成随机长串
wxyd.dayinfo.agent.trigger-token=
```

- [ ] **Step 3: 构建**（命令交给用户在宿主机跑）

Run: `mvn -pl app -am clean package -DskipTests` → Expected: BUILD SUCCESS

- [ ] **Step 4: 生产 env.properties 填 token 并重启实测**（用户操作，实现者给出步骤）

用户在 jar 内 `env.properties`（源码 `app/src/main/resources/env.properties`）加随机 token，`start.sh` 重启后：

Run:
```bash
TOKEN=$(unzip -p /apps/project/wxyd/app-1.0.0.jar BOOT-INF/classes/env.properties | grep '^wxyd.dayinfo.agent.trigger-token=' | cut -d= -f2-)
curl -s -X POST http://localhost:8090/api/common/dayinfo/agent/trigger -H "X-Trigger-Token: wrong"          # 期望 令牌不匹配
curl -s -X POST http://localhost:8090/api/common/dayinfo/agent/trigger -H "X-Trigger-Token: $TOKEN"         # 期望 已启动/未启用/未配置Key 文案
```

- [ ] **Step 5: Commit** `feat(dayinfo): 免登录令牌触发接口 common/dayinfo/agent/trigger`

### Task 2: 播种批次任务（V35 + DataInitializer）

**Files:**
- Modify: `app/src/main/java/com/cyz/config/DataInitializer.java`（`ensureBatchTaskTable` 内 seed 列表 + 日志文案）
- Create: `app/src/main/resources/sql/V35__dayinfo_agent_trigger.sql`

**Interfaces:**
- Consumes: `seedBatchTask(code, name, workDir, script, plan, timeoutSec)`（DataInitializer.java:735）、Task 1 的接口
- Produces: `batch_task` 中 task_code=`dayinfoAgent` 的启用任务

- [ ] **Step 1: DataInitializer 播种**

在 `seedBatchTask("dataScan", ...)` 之后追加（script 为单行，token 从 jar 内 env.properties 动态读取，不落库不明文）：

```java
            // 内置任务：金融日报生成触发（每天 08:00，经免登录令牌接口调内置智能体）
            seedBatchTask("dayinfoAgent", "金融日报生成触发", "/tmp",
                    "TOKEN=$(unzip -p /apps/project/wxyd/app-1.0.0.jar BOOT-INF/classes/env.properties "
                            + "| grep '^wxyd.dayinfo.agent.trigger-token=' | cut -d= -f2-); "
                            + "curl -sS -X POST http://127.0.0.1:8090/api/common/dayinfo/agent/trigger "
                            + "-H \"X-Trigger-Token: $TOKEN\"",
                    "0 0 8 * * ?", 600);
```

日志行改为：`batch_task 表就绪（批次任务：aiAgent 每日 08:00 / dataScan 每 10 分钟 / dayinfoAgent 每日 08:00 触发日报）`。

- [ ] **Step 2: 创建 `sql/V35__dayinfo_agent_trigger.sql`**（手工执行备份，INSERT IGNORE 与 seedBatchTask 字段一致，next_run_time 写 NULL）

- [ ] **Step 3: 构建**（同 Task 1 Step 3）

- [ ] **Step 4: 重启后验证播种**

Run: `curl -s -b <管理员会话> http://localhost:8090/api/batch/task/list | grep dayinfoAgent`
Expected: 出现 `dayinfoAgent`，plan=`0 0 8 * * ?`，enabled=1

- [ ] **Step 5: 手动执行一次验证全链路**（管理员在批次任务页点执行，或 `POST /api/batch/task/run`），确认 last_status=ok、last_log 含接口返回文案

- [ ] **Step 6: Commit** `feat(batch): 播种 dayinfoAgent 批次任务每天 08:00 触发日报生成`

### Task 3: 文档同步

**Files:**
- Modify: `docs/dayinfo-agent.md`（运行方式一节 + 配置表 + 顶部版本行）

**Interfaces:**
- Consumes: Task 1/2 落地结果
- Produces: 与代码一致的文档

- [ ] **Step 1: 更新文档**

- 「二、架构与数据流」触发源加一条：批次任务 `dayinfoAgent`（cron 08:00）→ curl `POST /api/common/dayinfo/agent/trigger`（`X-Trigger-Token`）→ `DayInfoController.agentTrigger` → `trigger(true)`；
- 「四、配置项」表加 `wxyd.dayinfo.agent.trigger-token`（留空=禁用）；
- 顶部代码版本行更新为本次日期与改动摘要。

- [ ] **Step 2: Commit**（与未提交代码改动合入同一 commit 或 docs commit 均可，最终 push 前保证代码与文档同在）

## 执行交接备注

- 生产（/apps/project/wxyd）的 env.properties 在 jar 内，改 token 需重新打包或由用户编辑源码 env.properties 后重打包；重启用 `/apps/project/wxyd/start.sh`。
- 旧外置 Python 任务 `aiAgent`（`/apps/GIT/aiAgent/.venv/bin/python agent.py`）仍在播种清单且可能仍在 DB 启用——它走旧加密回推链路，与本任务的 Java 智能体并存。是否停用由用户决定，不在本计划内。
