package com.nfu.pettravel.service;

import com.nfu.pettravel.enums.PaymentPolicy;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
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
    private final TradeMode tradeMode;
    private final Duration historicalTimeout;
    private final ZoneId historicalZone;

    @Autowired
    public OrderPaymentWindow(
            ObjectProvider<Clock> clocks,
            @Value("${pettravel.order.payment-timeout:15m}") Duration timeout,
            @Value("${pettravel.trade.mode:DEMO}") TradeMode tradeMode,
            @Value("${pettravel.order.legacy-payment-timeout:}") String historicalTimeout,
            @Value("${pettravel.order.legacy-payment-zone:}") String historicalZone) {
        this.clock = clocks.getIfAvailable(Clock::systemDefaultZone);
        this.timeout = timeout;
        this.tradeMode = tradeMode;
        this.historicalTimeout = historicalTimeout.isBlank() ? null : DurationStyle.detectAndParse(historicalTimeout);
        this.historicalZone = historicalZone.isBlank() ? null : ZoneId.of(historicalZone);
    }

    OrderPaymentWindow(ObjectProvider<Clock> clocks, Duration timeout) {
        this(clocks, timeout, TradeMode.DEMO, "", "");
    }

    @PostConstruct
    void validateConfiguration() {
        if (timeout.isNegative() || timeout.isZero() || timeout.getNano() != 0) {
            throw new IllegalArgumentException("新订单支付窗口必须是正整秒");
        }
        if ((historicalTimeout == null) != (historicalZone == null)
                || historicalTimeout != null && (historicalTimeout.isZero() || historicalTimeout.isNegative())) {
            throw new IllegalArgumentException("历史支付窗口和时区须按已核实配置成对设置");
        }
    }

    /**
     * 以历史订单使用的 JVM 时区获取原始决策时间。
     *
     * @return 订单本地时间
     */
    public LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    /** 旧支付时间字段沿用应用时区，实际渠道付款事实继续以 UTC 保存。 */
    public LocalDateTime legacyLocalTime(LocalDateTime utc) {
        return LocalDateTime.ofInstant(utc.toInstant(ZoneOffset.UTC), clock.getZone());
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

    /**
     * 从同一瞬间计算历史展示时间和 UTC 决策时间，避免两次采样跨过截止边界。
     */
    public PaymentTime sample() {
        Instant instant = clock.instant();
        return new PaymentTime(instant, LocalDateTime.ofInstant(instant, clock.getZone()));
    }

    public BookingTime bookingTime(LocalDateTime sessionStartsAtUtc) {
        PaymentTime sampled = sample();
        LocalDateTime createdAtUtc = sampled.utcSecond();
        LocalDateTime deadline = createdAtUtc.plus(timeout);
        if (sessionStartsAtUtc != null && deadline.isAfter(sessionStartsAtUtc)) {
            deadline = sessionStartsAtUtc;
        }
        return new BookingTime(sampled.localTime().truncatedTo(ChronoUnit.SECONDS), createdAtUtc, deadline);
    }

    /**
     * 网关模式只使用明确核实过的历史策略。缺少证据时保留历史待付供取消及人工处置。
     */
    public LocalDateTime historicalCutoff(PaymentTime decision) {
        if (historicalTimeout != null) {
            return LocalDateTime.ofInstant(decision.instant(), historicalZone).minus(historicalTimeout)
                    .truncatedTo(ChronoUnit.SECONDS);
        }
        return tradeMode == TradeMode.DEMO ? expiredCreationCutoff(decision.localTime()) : null;
    }

    public PaymentPolicy policyFor(BigDecimal amount) {
        if (amount.signum() == 0) {
            return PaymentPolicy.FREE;
        }
        return tradeMode == TradeMode.GATEWAY ? PaymentPolicy.GATEWAY : PaymentPolicy.DEMO;
    }

    public boolean permitsDemoPayment(PaymentPolicy policy) {
        return tradeMode == TradeMode.DEMO && (policy == null || policy == PaymentPolicy.DEMO);
    }

    public boolean gatewayMode() {
        return tradeMode == TradeMode.GATEWAY;
    }

    /**
     * 按现有支付窗口计算新场次最晚预约截止，避免活动开始时新订单仍在等待支付。
     *
     * @param startsAt 实际出发时刻
     * @return 能覆盖完整支付窗口的最晚预约截止
     */
    public LocalDateTime latestReservationDeadline(LocalDateTime startsAt) {
        return startsAt.minus(timeout);
    }

    public enum TradeMode { DEMO, GATEWAY }

    public record PaymentTime(Instant instant, LocalDateTime localTime) {
        public LocalDateTime utcSecond() {
            return LocalDateTime.ofInstant(instant, ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        }
    }

    public record BookingTime(LocalDateTime legacyCreationTime, LocalDateTime createdAtUtc,
                              LocalDateTime deadlineAtUtc) {
    }
}
