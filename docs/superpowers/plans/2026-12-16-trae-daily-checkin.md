# TRAE 每日签到 Job 实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** TraeClient 新增签到 status/claim（xdpool 派生头 Java 复刻），TraeCheckinJob 每天 09/19 点档自动签到领 50 credits，续命 TRAE 通道。

**Architecture:** 单账号单动作 → 独立 `TraeCheckinJob` 组件（照 `QoderCheckinJob` 模式）；头表派生算法照 xdpool `seededStream/deriveMarketUserId/deriveSessionId` Java 复刻到 `TraeClient`；签到状态挂 `TraeAdminController.status()`。

**Tech Stack:** Java 8 / Spring `@Scheduled` / OkHttp（`TraeClient.http` 复用）

**Spec:** `docs/superpowers/specs/2026-12-16-trae-daily-checkin-design.md`

## Global Constraints

- Java 8 语法；统一 `[TRAE]` 日志前缀；任何日志不落 token 值（全局约束）。
- 节奏伪装纪律：cron 分钟偏移用 `WbCreditAutomationService.slotMinuteOffset("trae-checkin")` 算出后**写死在 cron 里**（代码注释标明来源与算法），不整点触发。
- 编译须用户在宿主机跑 `mvn -pl app -am clean package -DskipTests`；本仓库无测试目录，验证=构建+实测。
- 文档同步强制：`docs/wbgateway-routing.md` 与代码同 commit。

## Review Focus

- uid 为空（凭据未登录态）→ 跳过签到不抛异常（`seededStream` 依赖 uid 做盐）。
- claim 返回 code!=0（如重复签到/活动关闭）→ 记日志、不重试轰炸；当日不再重试。
- token 失效（postJson 401/403 抛 IllegalStateException）→ Job 捕获记日志，不影响下次调度。
- 派生头算法偏差（seededStream counter 字节序/溢出）→ 已有实测成功的 Python 复刻作对照基准（`/tmp/trae-checkin-headers.sh` 生成逻辑），Java 实现需产出与 Python 一致的 Market-User-Id/Session 格式（uuid v4 位标记 / 64hex）。

---

### Task 1: TraeClient 签到方法 + 派生头

**Files:**
- Modify: `app/src/main/java/com/cyz/wbgateway/trae/TraeClient.java`（常量区加路径；新方法区加签到三方法+派生函数）

**Interfaces:**
- Produces:
  - `public synchronized JSONObject checkinStatus()` → `{checkedIn: boolean, enabled: boolean, dailyCredit: long, extraCredits: long}`（失败抛 RuntimeException）
  - `public synchronized Map<String,Object> checkinClaim()` → `{ok, code, message, credits}`（HTTP 层失败也归入 ok=false，不抛）
  - `static Map<String,String> checkinHeaders(TraeCredentialStore.Credential c)`（包内可见，测试对照用）

- [ ] **Step 1: TraeClient 加路径常量与派生函数**

路径常量区（`ENT_USAGE_PATH` 之后）：

```java
    private static final String CHECKIN_STATUS_PATH = "/trae/api/v2/ug/checkin_credits/status";
    private static final String CHECKIN_CLAIM_PATH = "/trae/api/v2/ug/checkin_credits/claim";
```

派生函数（私有 static，xdpool `seededStream/deriveMarketUserId/deriveSessionId` Java 复刻）：

```java
    /** sha256("salt:uid" + counter BE4) 流式字节流（xdpool seededStream 复刻） */
    private static byte[] seededStream(String uid, String salt, int nbytes) {
        byte[] prefix = (salt + ":" + uid).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(nbytes);
        int counter = 0;
        while (out.size() < nbytes) {
            java.security.MessageDigest h;
            try { h = java.security.MessageDigest.getInstance("SHA-256"); }
            catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
            h.update(prefix);
            h.update(new byte[]{(byte) (counter >>> 24), (byte) (counter >>> 16), (byte) (counter >>> 8), (byte) counter});
            byte[] d = h.digest();
            out.write(d, 0, Math.min(d.length, nbytes - out.size()));
            counter++;
        }
        return out.toByteArray();
    }

    /** X-Market-User-Id：流式 16B 派生 + uuid v4 位标记（xdpool deriveMarketUserId 复刻） */
    private static String deriveMarketUserId(String uid) {
        byte[] bs = seededStream(uid, "market", 16);
        bs[6] = (byte) ((bs[6] & 0x0f) | 0x40);
        bs[8] = (byte) ((bs[8] & 0x3f) | 0x80);
        StringBuilder hex = new StringBuilder(32);
        for (byte b : bs) hex.append(String.format("%02x", b));
        return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16)
                + "-" + hex.substring(16, 20) + "-" + hex.substring(20, 32);
    }

    /** Vscode-Sessionid：32B 流式派生 64 hex（xdpool deriveSessionId 复刻） */
    private static String deriveSessionId(String uid) {
        byte[] bs = seededStream(uid, "sess", 32);
        StringBuilder hex = new StringBuilder(64);
        for (byte b : bs) hex.append(String.format("%02x", b));
        return hex.toString();
    }
```

- [ ] **Step 2: checkinHeaders + status/claim 方法**

```java
    /* ==================== 每日签到领 credits ==================== */

    /** 签到头表（照 xdpool traeCheckinHeaders：市场/追踪头齐备，9004=缺头） */
    static Map<String, String> checkinHeaders(TraeCredentialStore.Credential c) {
        String uid = c.uid == null ? "" : c.uid;
        Map<String, String> h = new java.util.LinkedHashMap<>();
        h.put("Accept", "*/*");
        h.put("Accept-Language", "zh-CN");
        h.put("User-Agent", "VSCode 1.107.1 (TRAE SOLO CN)");
        h.put("Authorization", "Cloud-IDE-JWT " + c.accessToken);
        h.put("X-Market-Client-Id", "VSCode 1.107.1");
        h.put("X-Market-User-Id", deriveMarketUserId(uid));
        h.put("X-User-Region", "CN");
        h.put("X-Device-Id", c.deviceId);
        h.put("X-Lgw-Req-Sdk-Type", "3");
        h.put("Package-Type", "stable_cn");
        h.put("X-Lscbd-Aid", "787976");
        h.put("X-Lscbd-Platform", "windows");
        h.put("App-Version", IDE_VERSION);
        h.put("X-Tt-Trace-Id", "00-" + java.util.UUID.randomUUID().toString().replace("-", "") + "-01");
        h.put("Vscode-Sessionid", deriveSessionId(uid));
        h.put("X-Request-Id", java.util.UUID.randomUUID().toString());
        h.put("Sec-Fetch-Dest", "empty");
        h.put("Sec-Fetch-Mode", "no-cors");
        h.put("Sec-Fetch-Site", "none");
        return h;
    }

    public static class CheckinStatus {
        public boolean enabled;
        public boolean checkedIn;
        public long dailyCredit;
        public long extraCredits;
    }

    /** 查签到状态（enable/checked_in/daily credits）；HTTP 异常抛出由调用方兜 */
    public synchronized CheckinStatus checkinStatus() {
        TraeCredentialStore.Credential c = credential();
        JSONObject resp = postJson(UG_HOST + CHECKIN_STATUS_PATH, new JSONObject(), checkinHeaders(c));
        CheckinStatus s = new CheckinStatus();
        s.enabled = Boolean.TRUE.equals(resp.getBoolean("enable"));
        s.checkedIn = Boolean.TRUE.equals(resp.getBoolean("checked_in"));
        s.dailyCredit = resp.getLongValue("credits");
        s.extraCredits = resp.getLongValue("extra_credits");
        return s;
    }

    /** 领取当日签到奖励；返回 {ok, code, message, credits}，网络/HTTP 失败归 ok=false 不抛 */
    public synchronized Map<String, Object> checkinClaim() {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("ok", false);
        try {
            TraeCredentialStore.Credential c = credential();
            JSONObject resp = postJson(UG_HOST + CHECKIN_CLAIM_PATH, new JSONObject(), checkinHeaders(c));
            int code = resp.getIntValue("code");
            out.put("code", code);
            out.put("message", resp.getString("message"));
            out.put("ok", code == 0);
        } catch (IllegalStateException e) {
            out.put("message", e.getMessage());
        } catch (Exception e) {
            out.put("message", TraeCredentialStore.brief(e.getMessage()));
        }
        return out;
    }
```

- [ ] **Step 3: 构建**（用户宿主机跑 `mvn -pl app -am clean package -DskipTests`）

- [ ] **Step 4: Commit** `feat(trae): 签到 status/claim + xdpool 派生头 Java 复刻`

### Task 2: TraeCheckinJob 调度 + 状态展示

**Files:**
- Create: `app/src/main/java/com/cyz/wbgateway/trae/TraeCheckinJob.java`
- Modify: `app/src/main/java/com/cyz/wbgateway/trae/TraeClient.java`（status() 增加签到字段）
- Modify: `app/src/main/resources/application.yml`（开关与注释）

**Interfaces:**
- Consumes: Task 1 的 `checkinStatus()/checkinClaim()`
- Produces: `TraeCheckinJob` 每日 09/19 点档自动签到；`TraeClient.status()` body 多 `checkin` 对象

- [ ] **Step 1: 先算 cron 分钟偏移**

`WbCreditAutomationService.slotMinuteOffset("trae-checkin")` 的值，用一段 jshell 或直接在 Java 里算（实现时先跑一次拿值，设为 N）——cron 写死 `0 N 9,19 * * ?`，注释标明「偏移 = slotMinuteOffset(trae-checkin)，照节奏伪装纪律派生不整点触发」。

- [ ] **Step 2: TraeCheckinJob**

```java
package com.cyz.wbgateway.trae;

/**
 * TRAE 每日自动签到（领取 credits，实测企业账号每日 +50，claim 后 4008 解除）。
 * <p>
 * 双时段补跑（照 QoderCheckinJob 语义）：白天失败（未开机/网络抖动/限流）晚上还能补；
 * 上游 claim 幂等（已签返回 code!=0），重复调度无副作用。
 * cron 分钟偏移 = WbCreditAutomationService.slotMinuteOffset("trae-checkin")（节奏伪装纪律，
 * 见 docs/wbgateway-routing.md 第十四节）。
 */
@Component
@Slf4j
public class TraeCheckinJob {

    @Autowired
    private TraeClient client;

    @Value("${wxyd.trae.checkin-enabled:true}")
    private boolean enabled;

    private volatile String lastResult = "尚未运行";

    /** cron 分钟 = slotMinuteOffset("trae-checkin") 派生值 */
    @Scheduled(cron = "0 N 9,19 * * ?")
    public void daily() {
        if (!enabled) return;
        try {
            TraeClient.CheckinStatus s = client.checkinStatus();
            if (!s.enabled) { lastResult = "签到活动未开启"; log.info("[TRAE] 每日签到：签到活动未开启"); return; }
            if (s.checkedIn) { lastResult = "今日已签（+" + s.dailyCredit + "）"; return; }
            Map<String, Object> r = client.checkinClaim();
            boolean ok = Boolean.TRUE.equals(r.get("ok"));
            lastResult = (ok ? "已领取（+" + s.dailyCredit + "）" : "领取失败：" + r.get("message"));
            log.info("[TRAE] 每日自动签到：{}", lastResult);
        } catch (Exception e) {
            lastResult = "异常：" + TraeCredentialStore.brief(e.getMessage());
            log.warn("[TRAE] 每日自动签到异常：{}", e.getMessage());
        }
    }

    public String lastResult() { return lastResult; }
}
```

（N 为 Step 1 实算值；`TraeCredentialStore` import 或全限定照文件风格。）

- [ ] **Step 3: TraeClient.status() 挂签到状态**

`status()` 返回 map 里追加（懒查 status 接口，try/catch 失败塞 message）：

```java
        try {
            TraeClient.CheckinStatus cs = checkinStatus();
            Map<String, Object> ck = new LinkedHashMap<>();
            ck.put("enabled", cs.enabled);
            ck.put("checkedIn", cs.checkedIn);
            ck.put("dailyCredit", cs.dailyCredit);
            out.put("checkin", ck);
        } catch (Exception e) {
            out.put("checkin", java.util.Collections.singletonMap("message", TraeCredentialStore.brief(e.getMessage())));
        }
```

- [ ] **Step 4: application.yml 配置行**

```yaml
  # TRAE 每日自动签到（checkin_credits/claim，企业账号每日 +50 credits）：false 停用调度
  # wxyd.trae.checkin-enabled: true
```

（默认 true，注释行即可——照该文件既有注释开关风格；先 grep 确认 wxyd.trae 段落位置。）

- [ ] **Step 5: 构建 + 实测**（用户宿主机构建重启后）

```
curl 管理接口 gateway/admin/trae/status → 查 checkin.checkedIn（今天已手签，应为 true）
```

- [ ] **Step 6: Commit** `feat(trae): 每日自动签到 Job（09/19 点档双时段补跑）`

### Task 3: 文档同步

**Files:**
- Modify: `docs/wbgateway-routing.md`（第八节源码地图/配置表/签到结论行）

- [ ] **Step 1: 第八节补 TraeCheckinJob 行 + `wxyd.trae.checkin-enabled` 配置 + 版本行更新**

- [ ] **Step 2: Commit**（与代码同 commit 或紧随 docs commit）

## 执行交接备注

- 上一轮实测已手签今日（12-16），Step 5 只能验证「已签」状态展示；领取路径验证=明天看 `[TRAE] 每日自动签到` 日志。
- Python 对照基准（签到头实测成功的脚本）在会话 `/tmp/trae-checkin-headers.sh`，Java 复刻后可用其输出比对格式。
