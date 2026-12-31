# 实施计划：小泽助手 · 运维管理台 M1

| 项 | 内容 |
|----|------|
| 关联 PRD | `docs/plans/2026-12-31-xiaoze-ops-console-prd.md`（v0.2，已拍板） |
| 日期 | 2026-12-31 |
| M1 范围 | WebView2 壳 + app 内 Ops 底座（总览/服务控制/审计）+ **一键部署** + **日志中心** + **数据库备份/恢复** |
| 不在 M1 | 钉钉告警/巡检自愈、H5 只读、趋势图、配置/文件管理（M2，已定方向） |

---

## 0. 前置事实（已核实）

| 事实 | 值 |
|------|----|
| WebView2 Runtime | 已安装 `159.0.4402.78`（`C:\Program Files (x86)\Microsoft\EdgeWebView\Application`） |
| 应用运行身份 | WSL 内以 `root` 运行（PID 631），`systemctl`/`pkill` 可直接调用 |
| 健康检查 | `GET /api/actuator/health` → `{"status":"UP"}` |
| 鉴权 | Session `role == 0` 为管理员（参考 `DayInfoController.isAdmin` / `WbGatewayManageController`） |
| 建表惯例 | `DataInitializer` 中 `jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS ...")` 幂等建表 |
| 调度器 | `@Scheduled` 共用 `pool-size: 2` 调度器 |
| 钉钉推送 | 已有 `com.cyz.push.PushService.pushDingtalk(userId, robotId, title, markdown)`（M2 复用） |
| 部署约束 | 构建必须在 Windows 侧（WSL 内 mvn 拉不到私服 cfca/dubbov）；jar 目标 `/apps/project/wxyd/app-1.0.0.jar` |
| 备份路径 | `D:\app\wxyd\`（WSL 内 `/mnt/d/app/wxyd/`）；`D:\app` 已存在，`wxyd` 子目录待建 |
| 启动脚本 | `/apps/project/wxyd/start.sh`：杀 8090 旧进程 → `setsid nohup java -jar ... --server.port=8090`，日志 `nohup.out` |

---

## 1. 总体架构

```
┌──────────────────────────────────────────────────────────────┐
│ Windows 桌面壳（改造 scripts/wxyd-gui.ps1）                   │
│  · 单实例 Mutex/Event、托盘、开机自启（保留）                 │
│  · 电源：开机 / 关机 / WSL 保活（保留，必须由壳执行）          │
│  · 本地控制通道 HttpListener 127.0.0.1:18090（仅本机）         │
│      /shell/power/start|stop   /shell/deploy...              │
│  · WebView2 控件加载 http://localhost:8090/api/ops.html       │
│      应用未启动 → 显示本地「未开机 + 开机按钮」页              │
│  · 部署执行：Windows mvn 构建 → 备份 → wsl cp → start.sh →    │
│      健康检查 → 失败自动回滚                                  │
└──────────────┬───────────────────────────┬───────────────────┘
               │ HTTP localhost:8090       │ HTTP 127.0.0.1:18090
┌──────────────▼───────────────────────────▼───────────────────┐
│ app 内 Ops 模块（/api/ops/**，登录 + 管理员 role==0）          │
│  · OpsController / OpsService / OpsAuditService              │
│  · 状态采集：端口/JDBC/actuator/systemctl/资源/JVM             │
│  · 服务控制：systemctl restart mysql|cloudflared；应用重启走   │
│      detached 脚本（避免自杀请求未返回）                       │
│  · 日志：nohup.out 尾部读取 + 过滤；journalctl -u mysql/cloudflared │
│  · 备份：mysqldump → /mnt/d/app/wxyd/db/（保留 10 份）         │
│  · 审计：ops_audit 表                                         │
└──────────────────────────────────────────────────────────────┘
```

**分工原则**
- 电源/WSL 保活/部署执行 → 壳（跨 Windows+WSL 的能力，且应用挂了壳仍在）
- 状态/日志/备份/审计/页面 → app 内（运行在 WSL 内，直接操作本机资源；可远程访问）

---

## 2. 模块设计

### 2.1 Windows 壳（`scripts/wxyd-gui.ps1` 改造）

1. **WebView2 承载**
   - 引入 WebView2 SDK 托管 DLL：`Microsoft.Web.WebView2.Core.dll`、`Microsoft.Web.WebView2.WinForms.dll`、`WebView2Loader.dll`，放 `scripts/lib/`（从 NuGet `Microsoft.Web.WebView2` 离线包提取，随仓库提交）。
   - 窗体改为可调整大小（`Sizable`），默认 1180×760，标题「小泽助手 · 运维管理台」。
   - 启动逻辑：先检测 8090 → 若 UP 则 WebView2 导航 `http://localhost:8090/api/ops.html`；若 DOWN 则加载本地 `ops-offline.html`（内嵌字符串或 `scripts/ops-offline.html`），显示「未开机 + 开机按钮」，开机成功后自动导航到 ops.html。
   - 初始化失败（WebView2 不可用）→ 降级：打开系统默认浏览器 + 保留原 WinForms 状态页。
2. **本地控制通道**（`HttpListener`，前缀 `http://127.0.0.1:18090/`）
   - 仅绑定 127.0.0.1；响应头加 `Access-Control-Allow-Origin: http://localhost:8090`（以及 `http://127.0.0.1:8090`），处理 `OPTIONS` 预检。
   - 端点：
     | 端点 | 方法 | 说明 |
     |------|------|------|
     | `/shell/status` | GET | `{appUp, mysqlUp, pubUp, wslUp, keeperUp}` |
     | `/shell/power/start` | POST | 执行开机流程（起保活→等 MySQL→start.sh→等 8090），返回 jobId |
     | `/shell/power/stop` | POST | 确认后 pkill + `wsl --shutdown` |
     | `/shell/deploy` | POST | 触发一键部署，返回 jobId |
     | `/shell/deploy/status?jobId=` | GET | 阶段/进度/日志尾部/结果 |
     | `/shell/deploy/rollback` | POST | 回滚到上一版或指定 releases 文件 |
     | `/shell/deploy/history` | GET | releases 目录列表（时间/大小） |
   - 任务串行：同时只允许一个 job（busy 标志），重复请求返回 409。
3. **部署流水线（壳执行）**
   ```
   [1/5 构建]  cd D:\GIT\wxyd; mvn -pl app clean package -DskipTests   （捕获输出到 job 日志）
   [2/5 备份]  wsl: mkdir -p /apps/project/wxyd/releases
                cp app-1.0.0.jar releases/app-1.0.0-<yyyyMMddHHmmss>.jar；保留最近 5 份
   [3/5 拷贝]  wsl: cp /mnt/d/GIT/wxyd/app/target/app-1.0.0.jar /apps/project/wxyd/app-1.0.0.jar
   [4/5 重启]  wsl: /apps/project/wxyd/start.sh
   [5/5 校验]  轮询 http://127.0.0.1:8090/api/actuator/health（≤90s）且 200
                成功 → job=success，记录版本（jar mtime/大小 + git rev-parse --short HEAD）
                失败 → 自动回滚：cp releases/<最新> app-1.0.0.jar + start.sh + 校验 → job=rolled_back
   ```
4. **保留能力**：单实例 Mutex/Event 弹回居中、托盘、开机自动打开、防重复点击。
5. **托盘图标颜色**（可选 M1 末）：绿=全正常、黄=部分异常、红=应用不可用。

### 2.2 app 内 Ops 模块（新增包 `com.cyz.ops`）

**文件清单**
```
app/src/main/java/com/cyz/ops/
 ├─ OpsController.java        # @RequestMapping("/ops")，实现 CommController，管理员校验
 ├─ OpsService.java           # 状态采集、服务控制、日志读取、备份/恢复
 ├─ OpsAuditService.java      # 审计写入/查询
 └─ OpsMapper.java?           # 直接用 JdbcTemplate / 复用 MysqlMapper 均可（推荐 JdbcTemplate 简单）
app/src/main/resources/static/
 ├─ ops.html
 ├─ Assets/js/ops.js
 └─ Assets/css/ops.css
```

**表（DataInitializer 幂等建表）**
```sql
CREATE TABLE IF NOT EXISTS ops_audit (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT, username VARCHAR(64),
  action VARCHAR(64), params VARCHAR(2000),
  result VARCHAR(16), cost_ms INT,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  KEY idx_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

**鉴权**：所有 `/ops/**` 接口要求 `session.userId != null` 且 `role == 0`；非管理员返回 `ERROR000014`（复用现有错误码）。ops.html 未登录时跳 `login.html`。

**接口清单（app 侧，context-path=/api）**

| 接口 | 方法 | 说明 |
|------|------|------|
| `/ops/overview` | GET | 聚合：mysql/app/pub 状态、运行时长、JVM 堆、系统 CPU/内存/磁盘、保活进程、最近 10 条审计 |
| `/ops/service/list` | GET | 各服务明细（PID、运行时长、状态） |
| `/ops/service/restart` | POST | `name=mysql\|cloudflared\|app`；app 重启走异步脚本 |
| `/ops/logs` | GET | `source=app\|mysql\|cloudflared`、`tail=200`、`level=`、`keyword=`；返回 `{lines:[], size, truncated}` |
| `/ops/logs/download` | GET | 下载 nohup.out |
| `/ops/logs/clear` | POST | `truncate -s 0 nohup.out`（需确认词 `CLEAR`） |
| `/ops/backup/list` | GET | 扫描 `/mnt/d/app/wxyd/db/*.sql` |
| `/ops/backup/run` | POST | 手动备份 |
| `/ops/backup/restore` | POST | `file` + 确认词 `RESTORE`；先自动备份当前库再导入 |
| `/ops/audit/list` | GET | `limit=100` |

**关键实现细节**
- **状态采集**（缓存 5s，避免页面轮询打爆）：
  - MySQL：`SELECT 1`（JdbcTemplate）或 TCP 3306
  - 应用：自身 `RuntimeMXBean.getUptime()`
  - 公网隧道：`systemctl is-active cloudflared` + 异步 HTTP 探测 `https://wxyd.us.ci/api/actuator/health`（超时 2s，结果缓存 30s）
  - 资源：`/proc/meminfo`、`/proc/stat`（两次采样算 CPU）、`File("/").getTotalSpace()/getUsableSpace()`、`MemoryMXBean`
  - 保活：`pgrep -f "sleep infinity"`
- **应用重启**：`bash -c "nohup bash -c 'sleep 2; /apps/project/wxyd/start.sh' >/dev/null 2>&1 &"`，接口立即返回「重启指令已下发」，页面轮询状态。**不能直接同步调 start.sh**（它会 kill 8090 即自己，请求无响应）。
- **日志读取**：读 `nohup.out` 最后 256KB 按行切分取尾部 N 行；过滤用正则（`ERROR|WARN|INFO` 级别行 + 关键字包含）。`journalctl -u mysql -n 200 --no-pager`。
- **备份**：
  - 凭据来源：`Environment.getProperty("datasource.username")` / `datasource.password`（Spring 已解密/注入的值）；通过 `ProcessBuilder` 环境变量 `MYSQL_PWD` 传递，不出现在命令行/日志。
  - 命令：`mysqldump -h127.0.0.1 -u<user> --single-transaction --routines --databases wxyd` → 输出到 `/mnt/d/app/wxyd/db/wxyd_yyyyMMdd_HHmmss.sql`。
  - 目录创建：`mkdir -p /mnt/d/app/wxyd/db`。
  - 保留 10 份：按文件名排序删最旧。
  - 定时：`@Scheduled(cron = "0 0 3 * * ?")` 每日 03:00。
  - 恢复：先自动备份当前库（前缀 `pre-restore_`），再 `mysql -h127.0.0.1 -u<user> wxyd < file`，最后校验表数量。
- **审计**：所有 POST 写操作记录 `user/action/params(脱敏)/result/cost_ms`；密码等敏感字段不入库。

### 2.3 Web 前端（`ops.html` + `ops.js` + `ops.css`）

- 风格沿用暗色玻璃（`index.html` / `admin.css` 的变量），左侧导航 + 顶部全局状态条。
- M1 页面：**总览**、**服务**、**部署**、**日志**、**备份**、**审计**。
- 部署页/电源按钮调用壳通道 `http://127.0.0.1:18090/shell/...`；其余调用同源 `/api/ops/...`（携带 session cookie）。
- 壳通道不可用（比如浏览器直接打开 ops.html 而非 WebView2 壳）→ 部署页/电源按钮显示「请通过桌面端小泽助手操作」，其余只读功能正常。
- 轮询：状态 4s；部署 job 1s；日志 tail 1.5s（可暂停）。
- 危险操作：二次确认弹框 + 确认词（清空日志 `CLEAR`、恢复备份 `RESTORE`）。

---

## 3. 实施步骤（建议顺序）

| 步骤 | 内容 | 产出文件 |
|------|------|---------|
| S1 | 建 `ops_audit` 表 + Ops 后端骨架：鉴权、overview、service、audit | `com/cyz/ops/*`、`DataInitializer.java` |
| S2 | 日志后端：`/ops/logs`、download、clear | `OpsController/Service` |
| S3 | 备份后端：run/list/restore + 每日定时 + 保留 10 份 | `OpsService`、`OpsBackupJob` |
| S4 | 前端页面：ops.html / ops.js / ops.css（6 页签） | `static/ops.*`、`Assets/*` |
| S5 | 壳改造：WebView2 承载 + 本地通道 + 部署流水线 + 离线页 | `scripts/wxyd-gui.ps1`、`scripts/lib/*.dll`、`scripts/ops-offline.html` |
| S6 | 打包部署（Windows mvn → 拷 jar → WSL start.sh）+ 端到端验证 + 文档同步 | jar、验证记录 |

**注意**：S5 的 WebView2 DLL 需从 NuGet 离线包提取并随仓库提交；若网络受限，可先用系统 Edge 的 `--app` 模式临时验证，再补 DLL。

---

## 4. 验收清单

- [ ] 双击桌面「小泽助手」：应用已起 → WebView2 显示运维台总览；未起 → 显示未开机页 + 开机按钮
- [ ] 总览：4 个状态与真实一致，JVM/内存/磁盘数值正确，3s 内出结果
- [ ] 服务：重启 mysql / cloudflared 成功；重启应用 30s 内恢复
- [ ] 部署：点一键部署 → 构建日志滚动 → 成功提示版本；人为让构建失败 → 自动回滚上一版并标红
- [ ] 日志：app 实时 tail、ERROR 过滤、下载、清空（需确认词）；mysql/cloudflared 可看
- [ ] 备份：手动备份生成 `D:\app\wxyd\db\wxyd_*.sql`；超过 10 份自动删旧；恢复前自动备份当前库
- [ ] 审计：上述操作全部在审计页可见（时间/操作/结果/耗时）
- [ ] 非管理员访问 `/api/ops/**` 被拒；未登录跳登录页
- [ ] 壳通道仅 127.0.0.1 可访问

---

## 5. 风险与回退

| 风险 | 应对 |
|------|------|
| WebView2 在 PowerShell 加载 DLL 失败 | 降级为默认浏览器打开 ops.html；壳保留原状态页 |
| start.sh 杀掉自身导致重启接口无响应 | 异步 detached 脚本 + 立即返回 + 轮询 |
| mysqldump 凭据/权限问题 | 先用当前 datasource 凭据验证 `mysqldump --version` 与连通性 |
| WSL 内 `/mnt/d` 未挂载或权限 | 启动时检测 `Test-Path /mnt/d`，失败给出明确错误 |
| 部署失败导致应用不可用 | 流水线内置自动回滚（上一版 jar）；releases 保留 5 份 |
| 壳与 app 版本不一致 | ops.html 内做版本号检查（可选） |
