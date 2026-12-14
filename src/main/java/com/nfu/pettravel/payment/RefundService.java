package com.nfu.pettravel.payment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.entity.PaymentAttempt;
import com.nfu.pettravel.entity.RefundOrder;
import com.nfu.pettravel.entity.TradeException;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.PaymentAttemptStatus;
import com.nfu.pettravel.enums.PaymentPolicy;
import com.nfu.pettravel.enums.RefundOrderStatus;
import com.nfu.pettravel.enums.RefundPurpose;
import com.nfu.pettravel.enums.TradeExceptionStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.mapper.PaymentAttemptMapper;
import com.nfu.pettravel.mapper.RefundOrderMapper;
import com.nfu.pettravel.mapper.TradeExceptionMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 全额退款申请、审核和异常扣款处置。审核后先提交状态和命令，再允许工作线程调用渠道。
 *
 * @author Codex
 * @date 2026/12/14
 */
@Service
public class RefundService {
    private static final int PAGE_SIZE = 30;
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,128}");
    private static final Set<String> USER_REASONS = Set.of("CHANGE_OF_PLAN", "PET_UNAVAILABLE", "OTHER");
    private static final Set<String> AUTO_REFUND_REASONS = Set.of(
            "CAPTURE_AFTER_CLOSE", "DUPLICATE_PAYMENT", "LATE_PAYMENT", "CAPTURE_AFTER_TERMINAL");

    private final PaymentService trading;
    private final AppointmentOrderMapper orders;
    private final PaymentAttemptMapper payments;
    private final RefundOrderMapper refunds;
    private final TradeExceptionMapper exceptions;
    private final TradeJobQueue queue;
    private final TradeAudit audit;
    private final JdbcTemplate jdbc;

    RefundService(PaymentService trading, AppointmentOrderMapper orders, PaymentAttemptMapper payments,
                  RefundOrderMapper refunds, TradeExceptionMapper exceptions, TradeJobQueue queue,
                  TradeAudit audit, JdbcTemplate jdbc) {
        this.trading = trading;
        this.orders = orders;
        this.payments = payments;
        this.refunds = refunds;
        this.exceptions = exceptions;
        this.queue = queue;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public RefundView request(long userId, long orderId, String key, String reason) {
        if (key == null || !IDEMPOTENCY_KEY.matcher(key).matches() || reason == null || !USER_REASONS.contains(reason)) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
        AppointmentOrder order = requireOrder(orderId, userId);
        PaymentAttempt payment = requireCapturedPayment(order.getAppliedPaymentId());
        String hash = requestHash(payment.getId(), userId, reason);
        RefundOrder previous = refunds.selectOne(Wrappers.<RefundOrder>lambdaQuery()
                .eq(RefundOrder::getPaymentId, payment.getId())
                .eq(RefundOrder::getIdempotencyKey, key));
        if (previous != null) {
            if (!hash.equals(previous.getRequestHash()) || previous.getPurpose() != RefundPurpose.ORDER_CANCELLATION) {
                throw invalidState();
            }
            return view(previous);
        }

        LocalDateTime now = trading.now();
        requireRefundableOrder(order, payment.getId(), now);
        if (refunds.exists(Wrappers.<RefundOrder>lambdaQuery()
                .eq(RefundOrder::getPaymentId, payment.getId())
                .ne(RefundOrder::getStatus, RefundOrderStatus.REJECTED))) {
            // 渠道已接触过的退款只允许同号核对，已终止的退款也不能换号再次发送。
            throw invalidState();
        }
        RefundOrder refund = newRefund(payment, RefundPurpose.ORDER_CANCELLATION, RefundOrderStatus.REQUESTED,
                userId, key, hash, reason, now);
        refunds.insert(refund);
        return view(refund);
    }

    public List<RefundView> listOwned(long userId, long orderId) {
        AppointmentOrder order = orders.selectById(orderId);
        if (order == null || !Objects.equals(order.getUserId(), userId) || !Integer.valueOf(0).equals(order.getIsDeleted())) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return refunds.selectList(Wrappers.<RefundOrder>lambdaQuery()
                .eq(RefundOrder::getOrderId, orderId)
                .orderByDesc(RefundOrder::getId)
                .last("LIMIT " + PAGE_SIZE)).stream().map(RefundService::view).toList();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public RefundView review(long operator, String merchantNo, boolean approved) {
        RefundOrder selected = findByMerchant(merchantNo);
        AppointmentOrder order = requireOrder(selected.getOrderId(), null);
        RefundOrder refund = refunds.selectById(selected.getId());
        if (refund.getPurpose() != RefundPurpose.ORDER_CANCELLATION) {
            throw invalidState();
        }
        if (refund.getStatus() != RefundOrderStatus.REQUESTED) {
            // 审核重试读取已提交的决定，不重新发送原退款，也不改写审核人。
            boolean rejected = refund.getStatus() == RefundOrderStatus.REJECTED;
            if (refund.getReviewedBy() != null && approved != rejected) {
                return view(refund);
            }
            throw invalidState();
        }

        LocalDateTime now = trading.now();
        if (approved) {
            requireRefundableOrder(order, refund.getPaymentId(), now);
        }
        RefundOrderStatus decision = approved ? RefundOrderStatus.APPROVED : RefundOrderStatus.REJECTED;
        int changed = refunds.update(null, Wrappers.<RefundOrder>lambdaUpdate()
                .set(RefundOrder::getStatus, decision)
                .set(RefundOrder::getReviewedBy, operator)
                .set(RefundOrder::getReviewedAtUtc, now)
                .set(RefundOrder::getUpdateTimeUtc, now)
                .eq(RefundOrder::getId, refund.getId())
                .eq(RefundOrder::getStatus, RefundOrderStatus.REQUESTED));
        if (changed != 1) {
            throw invalidState();
        }
        audit.record(operator, order.getId(), refund.getId(), approved ? "REFUND_APPROVE" : "REFUND_REJECT",
                refund.getReasonCode(), now);
        if (approved) {
            queue.enqueueRefund(order.getId(), refund.getPaymentId(), refund.getId(), now);
        }
        return view(refunds.selectById(refund.getId()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public RefundView unfreeze(long operator, String merchantNo) {
        RefundOrder selected = findByMerchant(merchantNo);
        AppointmentOrder order = requireOrder(selected.getOrderId(), null);
        RefundOrder refund = refunds.selectById(selected.getId());
        LocalDateTime now = trading.now();
        if (refund.getPurpose() != RefundPurpose.ORDER_CANCELLATION || refund.getStatus() != RefundOrderStatus.FAILED) {
            throw invalidState();
        }
        requireRefundableOrder(order, refund.getPaymentId(), now);
        if (refund.getUnfrozenAtUtc() != null) {
            return view(refund);
        }
        boolean proved = exceptions.exists(Wrappers.<TradeException>lambdaQuery()
                .eq(TradeException::getRefundId, refund.getId())
                .eq(TradeException::getExceptionType, "REFUND_PROVIDER_FAILED")
                .isNotNull(TradeException::getFactId));
        if (!proved) {
            throw invalidState();
        }
        // 未消费的成功事实或协议冲突存在时，无法确认该退款没有资金影响。
        Boolean disputed = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM trade_fact_inbox f
                    WHERE f.merchant_refund_no = ? AND f.channel = ? AND f.provider_account = ?
                      AND (f.event_status = 'SUCCEEDED' OR EXISTS (
                          SELECT 1 FROM trade_exception x WHERE x.fact_id = f.id AND x.status <> 'RESOLVED'
                            AND x.exception_type <> 'REFUND_PROVIDER_FAILED'
                      ))
                )
                """, Boolean.class, merchantNo, refund.getChannel(), refund.getProviderAccount());
        if (Boolean.TRUE.equals(disputed)) {
            throw invalidState();
        }
        int changed = refunds.update(null, Wrappers.<RefundOrder>lambdaUpdate()
                .set(RefundOrder::getUnfrozenAtUtc, now)
                .set(RefundOrder::getUpdateTimeUtc, now)
                .eq(RefundOrder::getId, refund.getId())
                .eq(RefundOrder::getStatus, RefundOrderStatus.FAILED)
                .isNull(RefundOrder::getUnfrozenAtUtc));
        if (changed != 1) {
            throw invalidState();
        }
        exceptions.update(null, Wrappers.<TradeException>lambdaUpdate()
                .set(TradeException::getStatus, TradeExceptionStatus.RESOLVED)
                .set(TradeException::getHandledBy, operator)
                .set(TradeException::getUpdateTimeUtc, now)
                .eq(TradeException::getRefundId, refund.getId())
                .eq(TradeException::getExceptionType, "REFUND_PROVIDER_FAILED"));
        audit.record(operator, order.getId(), refund.getId(), "REFUND_UNFREEZE", "PROVIDER_CONFIRMED_NO_REFUND", now);
        return view(refunds.selectById(refund.getId()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean requestExceptionRefund(long orderId, long paymentId, String reason) {
        if (!AUTO_REFUND_REASONS.contains(reason)) {
            return false;
        }
        AppointmentOrder order = requireOrder(orderId, null);
        PaymentAttempt payment = requireCapturedPayment(paymentId);
        LocalDateTime now = trading.now();
        List<TradeException> issues = exceptions.selectList(Wrappers.<TradeException>lambdaQuery()
                .eq(TradeException::getOrderId, orderId).eq(TradeException::getPaymentId, paymentId)
                .eq(TradeException::getStatus, TradeExceptionStatus.OPEN)
                .eq(TradeException::getExceptionType, reason).isNull(TradeException::getRefundId));
        if (issues.isEmpty()) {
            return false;
        }
        if (!Objects.equals(payment.getOrderId(), order.getId()) || Objects.equals(order.getAppliedPaymentId(), paymentId)
                || trading.hasConflictingFacts(orderId)) {
            for (TradeException issue : issues) {
                issue.setStatus(TradeExceptionStatus.MANUAL_REVIEW);
                issue.setUpdateTimeUtc(now);
                exceptions.updateById(issue);
            }
            return false;
        }

        String key = "AUTO-" + paymentId;
        RefundOrder refund = refunds.selectOne(Wrappers.<RefundOrder>lambdaQuery()
                .eq(RefundOrder::getPaymentId, paymentId).eq(RefundOrder::getIdempotencyKey, key));
        if (refund == null) {
            refund = newRefund(payment, RefundPurpose.EXCEPTION_REFUND, RefundOrderStatus.APPROVED,
                    null, key, requestHash(paymentId, null, reason), reason, now);
            refunds.insert(refund);
            queue.enqueueRefund(orderId, paymentId, refund.getId(), now);
        }
        for (TradeException issue : issues) {
            issue.setRefundId(refund.getId());
            issue.setUpdateTimeUtc(now);
            exceptions.updateById(issue);
        }
        return true;
    }

    private AppointmentOrder requireOrder(long orderId, Long owner) {
        AppointmentOrder order = trading.lockOrder(orderId, owner);
        if (order == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return order;
    }

    private PaymentAttempt requireCapturedPayment(Long paymentId) {
        PaymentAttempt payment = paymentId == null ? null : payments.selectById(paymentId);
        if (payment == null || payment.getStatus() != PaymentAttemptStatus.SUCCEEDED
                || !PaymentService.CHANNEL.equals(payment.getChannel()) || payment.getAmountMinor() <= 0
                || payment.getProviderPaymentNo() == null || payment.getProviderPaidAtUtc() == null) {
            throw invalidState();
        }
        return payment;
    }

    private RefundOrder findByMerchant(String merchantNo) {
        RefundOrder refund = refunds.selectOne(Wrappers.<RefundOrder>lambdaQuery()
                .eq(RefundOrder::getMerchantRefundNo, merchantNo));
        if (refund == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND, "退款申请不存在");
        }
        return refund;
    }

    private void requireRefundableOrder(AppointmentOrder order, long paymentId, LocalDateTime now) {
        if (order.getPaymentPolicy() != PaymentPolicy.GATEWAY || order.getOrderStatus() != OrderStatus.PAID
                || !Objects.equals(order.getAppliedPaymentId(), paymentId) || order.getSessionStartsAt() == null
                || !now.isBefore(order.getSessionStartsAt()) || trading.hasConflictingFacts(order.getId())) {
            throw invalidState();
        }
    }

    private static RefundOrder newRefund(PaymentAttempt payment, RefundPurpose purpose, RefundOrderStatus status,
                                         Long userId, String key, String hash, String reason, LocalDateTime now) {
        RefundOrder refund = new RefundOrder();
        refund.setOrderId(payment.getOrderId());
        refund.setPaymentId(payment.getId());
        refund.setMerchantRefundNo("R" + UUID.randomUUID().toString().replace("-", ""));
        refund.setProviderAccount(payment.getProviderAccount());
        refund.setChannel(payment.getChannel());
        refund.setAmountMinor(payment.getAmountMinor());
        refund.setCurrency(payment.getCurrency());
        refund.setPurpose(purpose);
        refund.setStatus(status);
        refund.setReasonCode(reason);
        refund.setRequestedBy(userId);
        refund.setIdempotencyKey(key);
        refund.setRequestHash(hash);
        refund.setCreateTimeUtc(now);
        refund.setUpdateTimeUtc(now);
        return refund;
    }

    private static String requestHash(long paymentId, Long userId, String reason) {
        String input = paymentId + ":" + userId + ":" + reason;
        return TradeFactIngress.sha256(input.getBytes(StandardCharsets.UTF_8));
    }

    private static BusinessException invalidState() {
        return new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "当前订单或退款状态不允许该操作");
    }

    private static RefundView view(RefundOrder refund) {
        LocalDateTime refundedAt = refund.getProviderRefundedAtUtc();
        return new RefundView(Long.toString(refund.getOrderId()), refund.getMerchantRefundNo(),
                refund.getStatus(), refund.getPurpose(), refund.getAmountMinor(), refund.getCurrency(),
                refund.getReasonCode(), refundedAt == null ? null : refundedAt.toInstant(ZoneOffset.UTC),
                refund.getUnfrozenAtUtc() != null);
    }

    public record RefundView(String orderId, String merchantRefundNo, RefundOrderStatus status, RefundPurpose purpose,
                             long amountMinor, String currency, String reasonCode, Instant refundedAt, boolean unfrozen) {
    }
}
