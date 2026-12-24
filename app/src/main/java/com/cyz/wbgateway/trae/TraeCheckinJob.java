package com.cyz.wbgateway.trae;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * TRAE 每日自动签到（领取 credits）：企业账号每日 +50（实测 2026-12-16，claim 后 4008 判死解除）。
 * <p>
 * 双槽循环：企业槽 + 个人槽（个人槽受 {@code wxyd.trae.personal.enabled} 与凭据存在性门控）。
 * <p>
 * 双时段补跑（照 {@code QoderCheckinJob} 语义）：白天失败（未开机/网络抖动/限流）晚上还能补；
 * 上游 claim 对已签幂等（code!=0），重复调度无副作用。cron 分钟偏移 = 照
 * {@code WbCreditAutomationService.slotMinuteOffset} 节奏伪装纪律派生（"trae-checkin" 槽位
 * FNV-1a → 17），不整点触发，防机器签名风控（见 docs/wbgateway-routing.md 第十四节）。
 */
@Component
@Slf4j
public class TraeCheckinJob {

    @Autowired
    private TraeClient client;

    @Value("${wxyd.trae.checkin-enabled:true}")
    private boolean enabled;

    @Value("${wxyd.trae.personal.enabled:true}")
    private boolean personalEnabled;

    private volatile String lastResult = "尚未运行";

    /** 分钟 17 = slotMinuteOffset("trae-checkin")；9/19 点档各一次（白天失败晚上补） */
    @Scheduled(cron = "0 17 9,19 * * ?")
    public void daily() {
        if (!enabled) return;
        StringBuilder sb = new StringBuilder();
        runSlot(TraeClient.Slot.ENTERPRISE, "企业", sb);
        if (personalEnabled && client.isPersonalEnabled()) {
            runSlot(TraeClient.Slot.PERSONAL, "个人", sb);
        } else {
            sb.append("个人：未启用");
        }
        lastResult = sb.toString();
    }

    /** 单槽签到流程（status → claim）；结果追加 {@code <标签>：<结果>} 一行 */
    private void runSlot(TraeClient.Slot slot, String label, StringBuilder sb) {
        if (slot == TraeClient.Slot.PERSONAL) {
            // 无凭据跳过（credential() 走静默刷新，包 try/catch 归 null）
            try {
                if (client.credential(TraeClient.Slot.PERSONAL) == null) {
                    sb.append("个人：未登录，跳过；");
                    return;
                }
            } catch (Exception ignore) {
                sb.append("个人：未登录，跳过；");
                return;
            }
        }
        String line;
        try {
            TraeClient.CheckinStatus s = client.checkinStatus(slot);
            if (!s.enabled) {
                line = "签到活动未开启";
            } else if (s.checkedIn) {
                line = "今日已签（+" + s.dailyCredit + "）";
            } else {
                Map<String, Object> r = client.checkinClaim(slot);
                boolean ok = Boolean.TRUE.equals(r.get("ok"));
                line = ok ? "已领取（+" + s.dailyCredit + "）" : "领取失败：" + r.get("message");
            }
        } catch (Exception e) {
            line = "异常：" + TraeCredentialStore.brief(e.getMessage());
        }
        log.info("[TRAE] 每日自动签到（{}）：{}", label, line);
        sb.append(label).append("：").append(line).append(line.endsWith("；") ? "" : "；");
    }

    public String lastResult() {
        return lastResult;
    }
}
