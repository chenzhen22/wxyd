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

    private volatile String lastResult = "尚未运行";

    /** 分钟 17 = slotMinuteOffset("trae-checkin")；9/19 点档各一次（白天失败晚上补） */
    @Scheduled(cron = "0 17 9,19 * * ?")
    public void daily() {
        if (!enabled) return;
        try {
            TraeClient.CheckinStatus s = client.checkinStatus();
            if (!s.enabled) {
                lastResult = "签到活动未开启";
                log.info("[TRAE] 每日签到：签到活动未开启");
                return;
            }
            if (s.checkedIn) {
                lastResult = "今日已签（+" + s.dailyCredit + "）";
                return;
            }
            Map<String, Object> r = client.checkinClaim();
            boolean ok = Boolean.TRUE.equals(r.get("ok"));
            lastResult = ok ? "已领取（+" + s.dailyCredit + "）" : "领取失败：" + r.get("message");
            log.info("[TRAE] 每日自动签到：{}", lastResult);
        } catch (Exception e) {
            lastResult = "异常：" + TraeCredentialStore.brief(e.getMessage());
            log.warn("[TRAE] 每日自动签到异常：{}", e.getMessage());
        }
    }

    public String lastResult() {
        return lastResult;
    }
}
