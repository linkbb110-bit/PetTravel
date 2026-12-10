package com.nfu.pettravel.service;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

/**
 * 订单创建、支付与超时扫描共用的时钟与支付窗口。
 *
 * @author Codex
 * @date 2026/12/10
 */
@Component
public class OrderPaymentWindow {
    private final Clock clock;
    private final Duration timeout;

    public OrderPaymentWindow(
            ObjectProvider<Clock> clocks,
            @Value("${pettravel.order.payment-timeout:15m}") Duration timeout) {
        this.clock = clocks.getIfAvailable(Clock::systemDefaultZone);
        this.timeout = timeout;
    }

    /**
     * 以历史订单使用的 JVM 时区获取原始决策时间。
     *
     * @return 订单本地时间
     */
    public LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    /**
     * 先减去完整的支付窗口，再截断到创建时间列的秒精度。
     * 创建时间为整秒，因此截断不会改变大于或小于等于的比较结果。
     *
     * @param decisionTime 支付或超时扫描的决策时间
     * @return 已到期订单允许的最晚创建时间
     */
    public LocalDateTime expiredCreationCutoff(LocalDateTime decisionTime) {
        return decisionTime.minus(timeout).truncatedTo(ChronoUnit.SECONDS);
    }
}
