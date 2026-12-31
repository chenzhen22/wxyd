package com.cyz.ops;

import com.cyz.mapper.mysqlMapper.OpsMapper;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 运维管理台核心服务：状态采集、服务控制、日志读取、数据库备份/恢复、每日定时备份。
 * <p>
 * 应用在 WSL(Ubuntu) 内以 root 运行，可直接 systemctl / pkill / bash；
 * 所有外部命令经 {@link ProcessBuilder} 执行（不引第三方依赖）。
 */
@Service
@Slf4j
public class OpsService {

    /** 应用日志文件（start.sh 重定向输出） */
    @Value("${wxyd.ops.app-log:/apps/project/wxyd/nohup.out}")
    private String appLog;
    /** 应用启动脚本 */
    @Value("${wxyd.ops.start-script:/apps/project/wxyd/start.sh}")
    private String startScript;
    /** 数据库备份目录（Windows D:\app\wxyd\db 在 WSL 内的挂载路径） */
    @Value("${wxyd.ops.backup-dir:/mnt/d/app/wxyd/db}")
    private String backupDir;
    /** 备份保留份数 */
    @Value("${wxyd.ops.backup-keep:10}")
    private int backupKeep;
    /** 手动备份文件名前缀：<prefix>_yyyyMMdd_HHmmss.sql */
    @Value("${wxyd.ops.backup-prefix:wxyd}")
    private String backupPrefix;
    /** 恢复前自动备份文件名前缀 */
    @Value("${wxyd.ops.pre-restore-prefix:pre-restore}")
    private String preRestorePrefix;
    /** 公网健康检查地址 */
    @Value("${wxyd.ops.health-url:https://wxyd.us.ci/api/actuator/health}")
    private String healthUrl;
    /** 公网探测 User-Agent（Cloudflare 会拦截 Java 默认 UA） */
    @Value("${wxyd.ops.health-user-agent:Mozilla/5.0 (compatible; XiaozeOpsHealth/1.0)}")
    private String healthUserAgent;
    /** 日志读取窗口：nohup.out 最后 N 字节 */
    @Value("${wxyd.ops.log-window-bytes:262144}")
    private int logWindowBytes;
    /** overview 整体缓存毫秒（避免高频轮询重复执行 shell） */
    @Value("${wxyd.ops.overview-ttl-ms:5000}")
    private long overviewTtlMs;
    /** 公网健康探测结果缓存毫秒（避免每次轮询都打公网） */
    @Value("${wxyd.ops.public-ok-ttl-ms:30000}")
    private long publicOkTtlMs;
    /** 日志默认返回行数 / 单次最大行数 */
    @Value("${wxyd.ops.log-tail-default:200}")
    private int logTailDefault;
    @Value("${wxyd.ops.log-tail-max:2000}")
    private int logTailMax;
    /** 数据库主机 / 库名（mysqldump、mysql 导入用） */
    @Value("${wxyd.ops.db-host:127.0.0.1}")
    private String dbHost;
    @Value("${wxyd.ops.db-name:wxyd}")
    private String dbName;
    /** systemd 单元名 */
    @Value("${wxyd.ops.mysql-unit:mysql}")
    private String mysqlUnit;
    @Value("${wxyd.ops.tunnel-unit:cloudflared}")
    private String tunnelUnit;
    /** mysqld 进程名（pgrep -x） */
    @Value("${wxyd.ops.mysqld-process:mysqld}")
    private String mysqldProcess;
    /** WSL 保活进程特征串（pgrep -f） */
    @Value("${wxyd.ops.keeper-pattern:sleep infinity}")
    private String keeperPattern;
    /** 公网域名（服务列表展示用） */
    @Value("${wxyd.ops.public-host:wxyd.us.ci}")
    private String publicHost;
    /** 应用 / MySQL 端口（服务列表展示用） */
    @Value("${wxyd.ops.app-port:8090}")
    private int appPort;
    @Value("${wxyd.ops.mysql-port:3306}")
    private int mysqlPort;
    /** 外部命令超时（毫秒）：常规探测 / 重启 / 备份恢复 / 日志读取 */
    @Value("${wxyd.ops.cmd-timeout-ms:5000}")
    private long cmdTimeoutMs;
    @Value("${wxyd.ops.restart-timeout-ms:30000}")
    private long restartTimeoutMs;
    @Value("${wxyd.ops.backup-timeout-ms:300000}")
    private long backupTimeoutMs;
    @Value("${wxyd.ops.log-cmd-timeout-ms:10000}")
    private long logCmdTimeoutMs;
    /** 终端页单次命令默认/最大超时（毫秒）与输出截断上限（字节） */
    @Value("${wxyd.ops.exec-timeout-ms:30000}")
    private long execTimeoutMs;
    @Value("${wxyd.ops.exec-timeout-max:120000}")
    private long execTimeoutMax;
    @Value("${wxyd.ops.exec-output-limit:262144}")
    private int execOutputLimit;

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    /** 备份文件名中的时间戳：<prefix>_yyyyMMdd_HHmmss.sql */
    private static final Pattern BACKUP_TS = Pattern.compile("(\\d{8})_(\\d{6})\\.sql$");

    @Resource
    private OpsMapper opsMapper;

    @Resource
    @Qualifier("mysqlDataSource")
    private DataSource dataSource;

    @Resource
    private OpsAuditService auditService;

    /** overview 缓存 */
    private volatile Map<String, Object> overviewCache;
    private volatile long overviewCacheAt;

    /** 公网健康探测缓存 */
    private volatile Boolean publicOkCache;
    private volatile long publicOkCacheAt;

    /** 备份/恢复互斥（同时只允许一个任务，避免互相踩文件/库） */
    private final AtomicBoolean backupRunning = new AtomicBoolean(false);

    /* ==================== 总览 ==================== */

    /** 聚合状态（整体缓存 5 秒） */
    public synchronized Map<String, Object> overview() {
        long now = System.currentTimeMillis();
        Map<String, Object> cached = overviewCache;
        if (cached != null && now - overviewCacheAt < overviewTtlMs) {
            return cached;
        }
        Map<String, Object> body = new LinkedHashMap<>();

        // 应用自身：能响应即存活
        Map<String, Object> app = new LinkedHashMap<>();
        app.put("up", true);
        app.put("uptimeMs", ManagementFactory.getRuntimeMXBean().getUptime());
        app.put("pid", selfPid());
        body.put("app", app);

        // MySQL：SELECT 1 探测
        Map<String, Object> mysql = new LinkedHashMap<>();
        mysql.put("up", mysqlUp());
        body.put("mysql", mysql);

        // 公网隧道：本地 systemctl 状态 + 公网健康检查（缓存 wxyd.ops.public-ok-ttl-ms）
        String service = systemctlActive(tunnelUnit);
        Map<String, Object> tunnel = new LinkedHashMap<>();
        tunnel.put("up", "active".equals(service));
        tunnel.put("service", service);
        tunnel.put("publicOk", publicHealthOk());
        body.put("tunnel", tunnel);

        body.put("system", systemStats());

        // JVM 堆内存
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        long heapMax = heap.getMax() > 0 ? heap.getMax() : heap.getCommitted();
        Map<String, Object> jvm = new LinkedHashMap<>();
        jvm.put("heapUsedMb", heap.getUsed() / 1048576L);
        jvm.put("heapMaxMb", heapMax / 1048576L);
        body.put("jvm", jvm);

        // WSL 保活进程（sleep infinity）
        Map<String, Object> keeper = new LinkedHashMap<>();
        keeper.put("up", keeperUp());
        body.put("keeper", keeper);

        body.put("serverTime", LocalDateTime.now().format(FMT));

        overviewCache = body;
        overviewCacheAt = System.currentTimeMillis();
        return body;
    }

    /* ==================== 服务列表 / 重启 ==================== */

    /** 各服务明细（PID、运行时长、状态） */
    public List<Map<String, Object>> serviceList() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(serviceItem("app", "应用 (" + appPort + ")", true, selfPid(),
                ManagementFactory.getRuntimeMXBean().getUptime(), ""));
        list.add(serviceItem("mysql", "MySQL (" + mysqlPort + ")", mysqlUp(), mysqlPid(), 0L, ""));
        String tunnelActive = systemctlActive(tunnelUnit);
        list.add(serviceItem("cloudflared", "公网隧道", "active".equals(tunnelActive),
                pgrepPid("-f " + tunnelUnit), 0L, publicHost));
        list.add(serviceItem("keeper", "WSL 保活", keeperUp(),
                pgrepPid("-f " + shellQuote(keeperPattern)), 0L, keeperPattern));
        return list;
    }

    private static Map<String, Object> serviceItem(String name, String label, boolean up,
                                                   long pid, long uptimeMs, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("label", label);
        m.put("up", up);
        m.put("pid", pid);
        m.put("uptimeMs", uptimeMs);
        m.put("detail", detail);
        return m;
    }

    /**
     * 重启服务。
     * <ul>
     *   <li>mysql / cloudflared：同步 systemctl restart（超时 30s）</li>
     *   <li>app：异步下发（start.sh 会 kill 8090 即当前进程，不能同步等待），立即返回 accepted</li>
     * </ul>
     */
    public Map<String, Object> restart(String name) {
        if (name == null) {
            throw new IllegalArgumentException("缺少服务名 name");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if ("app".equals(name)) {
            // 延迟 2 秒再由 start.sh 重启：先让本接口的响应发出去
            CmdResult r = exec(cmdTimeoutMs, null, "bash", "-c",
                    "nohup bash -c 'sleep 2; " + shellQuote(startScript) + "' >/tmp/ops-restart.log 2>&1 &");
            boolean accepted = r.exitCode == 0;
            body.put("accepted", accepted);
            body.put("message", accepted ? "重启指令已下发" : "重启指令下发失败：" + brief(r.output));
            log.info("[OPS] 应用重启指令下发 accepted={}", accepted);
            return body;
        }
        if ("mysql".equals(name) || "cloudflared".equals(name)) {
            String unit = "mysql".equals(name) ? mysqlUnit : tunnelUnit;
            CmdResult r = exec(restartTimeoutMs, null, "bash", "-c", "systemctl restart " + unit);
            boolean ok = r.exitCode == 0;
            body.put("ok", ok);
            body.put("message", ok ? (name + " 重启成功") : (name + " 重启失败：" + brief(r.output)));
            log.info("[OPS] systemctl restart {} exit={} ok={}", name, r.exitCode, ok);
            return body;
        }
        throw new IllegalArgumentException("不支持的服务名：" + name + "（仅支持 app/mysql/cloudflared）");
    }

    /* ==================== WSL 终端 ==================== */

    /**
     * 终端页执行 bash 命令（管理员用，非交互单次执行）。
     * 超时可由前端指定（1s ~ exec-timeout-max，默认 exec-timeout-ms）；
     * 超长输出从头部截断（保留尾部，命令输出尾部通常更有用）。
     */
    public Map<String, Object> execShell(String command, String timeoutStr) {
        if (command == null || command.trim().isEmpty()) {
            throw new IllegalArgumentException("命令不能为空");
        }
        long timeout = execTimeoutMs;
        if (timeoutStr != null && !timeoutStr.trim().isEmpty()) {
            try {
                timeout = Long.parseLong(timeoutStr.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("timeout 参数非法：" + timeoutStr);
            }
        }
        if (timeout < 1000) timeout = 1000;
        if (timeout > execTimeoutMax) timeout = execTimeoutMax;

        long start = System.currentTimeMillis();
        CmdResult r = exec(timeout, null, "bash", "-c", command);
        long costMs = System.currentTimeMillis() - start;

        String output = r.output == null ? "" : r.output;
        boolean truncated = false;
        if (output.length() > execOutputLimit) {
            output = "…（前段输出过长已省略，仅保留尾部）\n" + output.substring(output.length() - execOutputLimit);
            truncated = true;
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("output", output);
        body.put("exitCode", r.exitCode);
        body.put("costMs", costMs);
        body.put("truncated", truncated);
        return body;
    }

    /* ==================== 日志 ==================== */

    /**
     * 读取日志。
     * <ul>
     *   <li>app：读取 nohup.out 最后 256KB 按行切分（UTF-8）</li>
     *   <li>mysql / cloudflared：journalctl -u &lt;unit&gt; -n tail --no-pager</li>
     * </ul>
     * level / keyword 过滤在 Java 内做（忽略大小写），最后取末尾 tail 行。
     * 返回的 total 为过滤前（256KB 窗口内 / journalctl 输出）总行数。
     */
    public Map<String, Object> logs(String source, String tailStr, String level, String keyword) {
        String src = (source == null || source.trim().isEmpty()) ? "app" : source.trim().toLowerCase(Locale.ROOT);
        int tail = logTailDefault;
        if (tailStr != null && !tailStr.trim().isEmpty()) {
            try {
                tail = Integer.parseInt(tailStr.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("tail 参数非法：" + tailStr);
            }
        }
        if (tail < 1) tail = 1;
        if (tail > logTailMax) tail = logTailMax;
        String lvl = level == null ? "" : level.trim();
        String kw = keyword == null ? "" : keyword.trim();

        List<String> rawLines;
        long fileSize = 0L;
        if ("app".equals(src)) {
            File f = new File(appLog);
            if (f.isFile()) fileSize = f.length();
            rawLines = readTailLines(f, logWindowBytes);
        } else if ("mysql".equals(src) || "cloudflared".equals(src)) {
            String unit = "mysql".equals(src) ? mysqlUnit : tunnelUnit;
            CmdResult r = exec(logCmdTimeoutMs, null, "bash", "-c",
                    "journalctl -u " + unit + " -n " + tail + " --no-pager");
            rawLines = splitLines(r.output == null ? "" : r.output);
        } else {
            throw new IllegalArgumentException("不支持的日志源：" + source + "（仅支持 app/mysql/cloudflared）");
        }

        // total 为过滤前（窗口内）总行数
        int total = rawLines.size();
        List<String> filtered = new ArrayList<>();
        for (String line : rawLines) {
            if (!lvl.isEmpty() && !containsIgnoreCase(line, lvl)) continue;
            if (!kw.isEmpty() && !containsIgnoreCase(line, kw)) continue;
            filtered.add(line);
        }
        int from = Math.max(0, filtered.size() - tail);
        List<String> lines = new ArrayList<>(filtered.subList(from, filtered.size()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", src);
        body.put("lines", lines);
        body.put("total", total);
        body.put("fileSize", fileSize);
        return body;
    }

    /** 下载 nohup.out 原始内容（文件不存在返回空字节） */
    public byte[] downloadAppLog() {
        File f = new File(appLog);
        if (!f.isFile()) {
            return new byte[0];
        }
        try {
            return Files.readAllBytes(f.toPath());
        } catch (Exception e) {
            throw new IllegalStateException("读取日志失败：" + e.getMessage());
        }
    }

    /** 清空 nohup.out（truncate -s 0） */
    public Map<String, Object> clearAppLog() {
        CmdResult r = exec(logCmdTimeoutMs, null, "bash", "-c", "truncate -s 0 " + shellQuote(appLog));
        boolean ok = r.exitCode == 0;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cleared", ok);
        if (!ok) {
            body.put("message", "清空日志失败：" + brief(r.output));
        }
        log.info("[OPS] 清空应用日志 ok={}", ok);
        return body;
    }

    /* ==================== 数据库备份 / 恢复 ==================== */

    /** 备份列表（按文件时间倒序；目录不存在返回空数组） */
    public Map<String, Object> backupList() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dir", backupDir);
        body.put("keep", backupKeep);
        List<Map<String, Object>> files = new ArrayList<>();
        File dir = new File(backupDir);
        File[] arr = dir.isDirectory() ? dir.listFiles((d, n) -> n.endsWith(".sql")) : null;
        if (arr != null) {
            Arrays.sort(arr, (a, b) -> {
                int cmp = Long.compare(b.lastModified(), a.lastModified());
                return cmp != 0 ? cmp : b.getName().compareTo(a.getName());
            });
            for (File f : arr) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("file", f.getName());
                item.put("size", f.length());
                item.put("time", LocalDateTime.ofInstant(
                        Instant.ofEpochMilli(f.lastModified()), ZoneId.systemDefault()).format(FMT));
                files.add(item);
            }
        }
        body.put("files", files);
        return body;
    }

    /** 手动立即备份 */
    public Map<String, Object> backup() {
        if (!backupRunning.compareAndSet(false, true)) {
            throw new IllegalStateException("已有备份/恢复任务在执行中，请稍后再试");
        }
        try {
            return doBackup(backupPrefix);
        } finally {
            backupRunning.set(false);
        }
    }

    /**
     * 从备份文件恢复：先自动备份当前库为 pre-restore_yyyyMMdd_HHmmss.sql，再导入。
     * 文件名仅允许 [A-Za-z0-9_.-] 且以 .sql 结尾并存在于备份目录（防路径穿越）。
     */
    public Map<String, Object> restore(String file) {
        if (file == null || file.trim().isEmpty()) {
            throw new IllegalArgumentException("请选择要恢复的备份文件");
        }
        String name = file.trim();
        if (!name.matches("[A-Za-z0-9_.-]+") || !name.endsWith(".sql") || name.contains("..")) {
            throw new IllegalArgumentException("备份文件名非法：" + name);
        }
        File target = new File(backupDir, name);
        if (!target.isFile()) {
            throw new IllegalArgumentException("备份文件不存在：" + name);
        }
        if (!backupRunning.compareAndSet(false, true)) {
            throw new IllegalStateException("已有备份/恢复任务在执行中，请稍后再试");
        }
        try {
            // 1. 先自动备份当前库，失败则中止恢复
            Map<String, Object> pre = doBackup(preRestorePrefix);
            String preFile = String.valueOf(pre.get("file"));
            // 2. 导入备份（密码走 MYSQL_PWD 环境变量，不出现在命令行/日志）
            String cmd = "mysql -h" + dbHost + " -u" + shellQuote(dbUsername())
                    + " " + dbName + " < " + shellQuote(target.getAbsolutePath());
            CmdResult r = exec(backupTimeoutMs, envWithPwd(dbPassword()), "bash", "-c", cmd);
            if (r.exitCode != 0) {
                throw new IllegalStateException("恢复失败（exit=" + r.exitCode + "）：" + brief(r.output));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("restored", name);
            body.put("preBackup", preFile);
            log.info("[OPS] 数据库已从 {} 恢复（恢复前自动备份 {}）", name, preFile);
            return body;
        } finally {
            backupRunning.set(false);
        }
    }

    /** 每日定时备份（cron 见配置 wxyd.ops.schedule-cron，默认 03:00；写审计，操作人记为 system） */
    @Scheduled(cron = "${wxyd.ops.schedule-cron:0 0 3 * * ?}")
    public void scheduledBackup() {
        long start = System.currentTimeMillis();
        try {
            Map<String, Object> body = backup();
            auditService.record(0L, "system", "backup:auto", "file=" + body.get("file"),
                    "ok", (int) (System.currentTimeMillis() - start));
            log.info("[OPS] 每日定时备份成功：{}", body.get("file"));
        } catch (Exception e) {
            auditService.record(0L, "system", "backup:auto", "", "fail",
                    (int) (System.currentTimeMillis() - start));
            log.warn("[OPS] 每日定时备份失败：{}", e.getMessage());
        }
    }

    /** 执行 mysqldump，返回 {file, size}；成功后按保留策略清理旧备份 */
    private Map<String, Object> doBackup(String prefix) {
        CmdResult mk = exec(logCmdTimeoutMs, null, "bash", "-c", "mkdir -p " + shellQuote(backupDir));
        if (mk.exitCode != 0) {
            throw new IllegalStateException("创建备份目录失败：" + brief(mk.output));
        }
        String fileName = prefix + "_" + LocalDateTime.now().format(FILE_TS) + ".sql";
        File target = new File(backupDir, fileName);
        // 密码通过 MYSQL_PWD 环境变量传递，不出现在命令行/日志
        String cmd = "mysqldump -h" + dbHost + " -u" + shellQuote(dbUsername())
                + " --single-transaction --routines --databases " + dbName
                + " > " + shellQuote(target.getAbsolutePath());
        CmdResult r = exec(backupTimeoutMs, envWithPwd(dbPassword()), "bash", "-c", cmd);
        if (r.exitCode != 0 || !target.isFile() || target.length() <= 0) {
            // 失败时清理可能产生的半成品文件，避免被当成可用备份
            if (target.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            throw new IllegalStateException("mysqldump 执行失败：" + brief(r.output));
        }
        pruneBackups();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("file", fileName);
        body.put("size", target.length());
        log.info("[OPS] 数据库备份完成 {}（{} 字节）", fileName, target.length());
        return body;
    }

    /** 保留最近 backupKeep 份，删除最旧的（按文件名中的时间戳升序，解析失败回退文件修改时间） */
    private void pruneBackups() {
        File dir = new File(backupDir);
        File[] files = dir.listFiles((d, n) -> n.endsWith(".sql"));
        if (files == null || files.length <= backupKeep) {
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(OpsService::backupFileTime).thenComparing(File::getName));
        int remove = files.length - backupKeep;
        for (int i = 0; i < remove; i++) {
            if (files[i].delete()) {
                log.info("[OPS] 清理旧备份 {}", files[i].getName());
            }
        }
    }

    private static long backupFileTime(File f) {
        Matcher m = BACKUP_TS.matcher(f.getName());
        if (m.find()) {
            try {
                return LocalDateTime.parse(m.group(1) + "_" + m.group(2), FILE_TS)
                        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            } catch (Exception ignore) {
                // 解析失败回退文件修改时间
            }
        }
        return f.lastModified();
    }

    /* ==================== 状态采集工具 ==================== */

    /** MySQL 探活（SQL 见 mapper/OpsMapper.xml 的 ping） */
    private boolean mysqlUp() {
        try {
            Integer v = opsMapper.ping();
            return v != null && v == 1;
        } catch (Exception e) {
            return false;
        }
    }

    /** 公网健康检查（结果缓存 wxyd.ops.public-ok-ttl-ms） */
    private boolean publicHealthOk() {
        long now = System.currentTimeMillis();
        Boolean cached = publicOkCache;
        if (cached != null && now - publicOkCacheAt < publicOkTtlMs) {
            return cached;
        }
        boolean ok = false;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(healthUrl).openConnection();
            conn.setRequestMethod("GET");
            // Cloudflare 会拦截 Java 默认 UA（Java/1.8.x 返回 403），需伪装成普通客户端
            conn.setRequestProperty("User-Agent", healthUserAgent);
            // 经 Cloudflare 隧道回源，TLS 握手 + 回源偶发超过 2 秒，放宽超时避免误判离线
            conn.setConnectTimeout((int) cmdTimeoutMs);
            conn.setReadTimeout((int) cmdTimeoutMs);
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            ok = code == 200;
            // 消费响应体，便于连接复用/释放
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in != null) {
                try (InputStream s = in) {
                    byte[] buf = new byte[1024];
                    while (s.read(buf) != -1) {
                        // 丢弃内容
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[OPS] 公网健康探测失败：{}", e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        publicOkCache = ok;
        publicOkCacheAt = System.currentTimeMillis();
        return ok;
    }

    /** systemctl is-active &lt;unit&gt; 输出（active / inactive / failed / unknown） */
    private String systemctlActive(String unit) {
        CmdResult r = exec(cmdTimeoutMs, null, "bash", "-c", "systemctl is-active " + unit);
        String out = r.output == null ? "" : r.output.trim();
        if (out.isEmpty()) return "unknown";
        // 取首行，避免异常时带多行提示
        int nl = out.indexOf('\n');
        return (nl > 0 ? out.substring(0, nl) : out).trim();
    }

    /** WSL 保活进程：pgrep -f &lt;keeper-pattern&gt; 退出码 0 即存活 */
    private boolean keeperUp() {
        CmdResult r = exec(cmdTimeoutMs, null, "bash", "-c", "pgrep -f " + shellQuote(keeperPattern));
        return r.exitCode == 0;
    }

    /** 自身 PID（RuntimeMXBean name 形如 "pid@host"） */
    private static long selfPid() {
        String name = ManagementFactory.getRuntimeMXBean().getName();
        if (name != null) {
            int at = name.indexOf('@');
            String pid = at > 0 ? name.substring(0, at) : name;
            try {
                return Long.parseLong(pid);
            } catch (NumberFormatException ignore) {
                // 解析失败返回 0
            }
        }
        return 0L;
    }

    /** pgrep 取第一个 PID（args 为代码内常量，不含外部输入） */
    private long pgrepPid(String args) {
        CmdResult r = exec(cmdTimeoutMs, null, "bash", "-c", "pgrep " + args + " | head -n 1");
        try {
            String out = r.output == null ? "" : r.output.trim();
            if (!out.isEmpty()) {
                return Long.parseLong(out.split("\\s+")[0]);
            }
        } catch (Exception ignore) {
            // 取不到填 0
        }
        return 0L;
    }

    /** MySQL PID：优先 pgrep -x &lt;mysqld-process&gt;，取不到回退 systemctl MainPID */
    private long mysqlPid() {
        long pid = pgrepPid("-x " + mysqldProcess);
        if (pid > 0) return pid;
        CmdResult r = exec(cmdTimeoutMs, null, "bash", "-c", "systemctl show -p MainPID --value " + mysqlUnit);
        try {
            String out = r.output == null ? "" : r.output.trim();
            if (!out.isEmpty()) {
                long v = Long.parseLong(out);
                if (v > 0) return v;
            }
        } catch (Exception ignore) {
            // 取不到填 0
        }
        return 0L;
    }

    /** 系统资源：CPU（/proc/stat 两次采样 200ms）、内存（/proc/meminfo）、磁盘（/） */
    private Map<String, Object> systemStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cpuPercent", cpuPercent());
        long[] mem = memInfoMb();
        m.put("memUsedMb", mem[0]);
        m.put("memTotalMb", mem[1]);
        File root = new File("/");
        long total = root.getTotalSpace();
        long usable = root.getUsableSpace();
        long used = Math.max(0, total - usable);
        m.put("diskUsedGb", round1(used / 1073741824.0));
        m.put("diskTotalGb", round1(total / 1073741824.0));
        m.put("diskPercent", total > 0 ? round1(used * 100.0 / total) : 0.0);
        return m;
    }

    /** CPU 使用率：/proc/stat 两次采样间隔 200ms */
    private static double cpuPercent() {
        try {
            long[] a = readCpuTimes();
            if (a == null) return 0.0;
            Thread.sleep(200L);
            long[] b = readCpuTimes();
            if (b == null) return 0.0;
            long dTotal = b[0] - a[0];
            long dIdle = b[1] - a[1];
            if (dTotal <= 0) return 0.0;
            double pct = (1.0 - (double) dIdle / dTotal) * 100.0;
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
            return round1(pct);
        } catch (Exception e) {
            return 0.0;
        }
    }

    /** 读取 /proc/stat 首行 cpu 累计值：返回 [total, idle+iowait] */
    private static long[] readCpuTimes() throws Exception {
        List<String> lines = Files.readAllLines(Paths.get("/proc/stat"), StandardCharsets.UTF_8);
        for (String line : lines) {
            if (line.startsWith("cpu ")) {
                String[] p = line.trim().split("\\s+");
                long total = 0, idle = 0;
                // p[0]=cpu，p[1..8]=user nice system idle iowait irq softirq steal
                for (int i = 1; i < p.length && i <= 8; i++) {
                    long v = Long.parseLong(p[i]);
                    total += v;
                    if (i == 4 || i == 5) idle += v;
                }
                return new long[]{total, idle};
            }
        }
        return null;
    }

    /** /proc/meminfo → [memUsedMb, memTotalMb] */
    private static long[] memInfoMb() {
        long totalKb = 0, availKb = 0, freeKb = 0, buffersKb = 0, cachedKb = 0;
        boolean hasAvail = false;
        try {
            for (String line : Files.readAllLines(Paths.get("/proc/meminfo"), StandardCharsets.UTF_8)) {
                String[] p = line.trim().split("\\s+");
                if (p.length < 2) continue;
                long kb;
                try {
                    kb = Long.parseLong(p[1]);
                } catch (NumberFormatException e) {
                    continue;
                }
                if ("MemTotal:".equals(p[0])) totalKb = kb;
                else if ("MemAvailable:".equals(p[0])) { availKb = kb; hasAvail = true; }
                else if ("MemFree:".equals(p[0])) freeKb = kb;
                else if ("Buffers:".equals(p[0])) buffersKb = kb;
                else if ("Cached:".equals(p[0])) cachedKb = kb;
            }
        } catch (Exception e) {
            return new long[]{0L, 0L};
        }
        if (!hasAvail) {
            // 老内核无 MemAvailable 时近似：MemFree + Buffers + Cached
            availKb = freeKb + buffersKb + cachedKb;
        }
        long usedKb = Math.max(0, totalKb - availKb);
        return new long[]{usedKb / 1024L, totalKb / 1024L};
    }

    /* ==================== 日志读取工具 ==================== */

    /** 读取文件最后 maxBytes 字节并按行切分；窗口起点落在行中间时丢弃首个残缺行 */
    private static List<String> readTailLines(File file, int maxBytes) {
        if (file == null || !file.isFile()) {
            return new ArrayList<>();
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            int size = (int) Math.min(len, maxBytes);
            byte[] buf = new byte[size];
            raf.seek(len - size);
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            if (len > size) {
                int nl = text.indexOf('\n');
                text = nl >= 0 ? text.substring(nl + 1) : "";
            }
            return splitLines(text);
        } catch (Exception e) {
            log.warn("[OPS] 读取日志失败 {}：{}", file.getAbsolutePath(), e.getMessage());
            return new ArrayList<>();
        }
    }

    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return lines;
        }
        String[] arr = text.split("\\r?\\n", -1);
        int end = arr.length;
        while (end > 0 && arr[end - 1].isEmpty()) {
            end--;
        }
        for (int i = 0; i < end; i++) {
            lines.add(arr[i]);
        }
        return lines;
    }

    private static boolean containsIgnoreCase(String line, String needle) {
        return line.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    /* ==================== 数据库凭据 ==================== */

    /** 数据库用户名（优先 HikariDataSource 配置值） */
    private String dbUsername() {
        if (dataSource instanceof HikariDataSource) {
            String u = ((HikariDataSource) dataSource).getUsername();
            if (u != null && !u.isEmpty()) return u;
        }
        try (Connection c = dataSource.getConnection()) {
            String u = c.getMetaData().getUserName();
            if (u != null && !u.isEmpty()) {
                // MySQL 的 getUserName() 可能带 @host 后缀，截断
                int at = u.indexOf('@');
                return at > 0 ? u.substring(0, at) : u;
            }
        } catch (Exception e) {
            log.warn("[OPS] 读取数据库用户名失败：{}", e.getMessage());
        }
        return "root";
    }

    /** 数据库密码（仅通过 MYSQL_PWD 环境变量传给子进程，不出现在命令行/日志） */
    private String dbPassword() {
        if (dataSource instanceof HikariDataSource) {
            String p = ((HikariDataSource) dataSource).getPassword();
            return p == null ? "" : p;
        }
        return "";
    }

    private static Map<String, String> envWithPwd(String password) {
        Map<String, String> env = new HashMap<>();
        if (password != null && !password.isEmpty()) {
            env.put("MYSQL_PWD", password);
        }
        return env;
    }

    /* ==================== 外部命令执行 ==================== */

    private static class CmdResult {
        int exitCode = -1;
        String output = "";
    }

    /**
     * 执行外部命令（bash -c），带超时；超时后强制销毁。
     * 输出（合并 stderr）由独立线程读取，避免管道写满阻塞子进程。
     */
    private static CmdResult exec(long timeoutMs, Map<String, String> env, String... cmd) {
        CmdResult r = new CmdResult();
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (env != null && !env.isEmpty()) {
                pb.environment().putAll(env);
            }
            pb.redirectErrorStream(true);
            p = pb.start();
            try {
                p.getOutputStream().close();
            } catch (Exception ignore) {
                // 无需 stdin
            }
            final Process proc = p;
            final ByteArrayOutputStream bos = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        bos.write(buf, 0, n);
                    }
                } catch (Exception ignore) {
                    // 进程被强制销毁时读流中断属正常
                }
            }, "ops-cmd-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS);
                r.exitCode = -1;
            } else {
                r.exitCode = p.exitValue();
            }
            reader.join(1000L);
            r.output = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            r.exitCode = -1;
            r.output = e.getMessage() == null ? e.toString() : e.getMessage();
            if (p != null) {
                try {
                    p.destroyForcibly();
                } catch (Exception ignore) {
                    // 忽略
                }
            }
        }
        return r;
    }

    private static String shellQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static String brief(String msg) {
        if (msg == null) return "";
        String s = msg.trim();
        return s.length() > 200 ? s.substring(0, 200) : s;
    }
}
