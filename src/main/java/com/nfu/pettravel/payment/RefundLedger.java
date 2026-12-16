package com.nfu.pettravel.payment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.entity.PaymentAttempt;
import com.nfu.pettravel.entity.RefundOrder;
import com.nfu.pettravel.entity.TradeException;
import com.nfu.pettravel.entity.TradeFact;
import com.nfu.pettravel.entity.TradeOperation;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.PaymentAttemptStatus;
import com.nfu.pettravel.enums.PaymentPolicy;
import com.nfu.pettravel.enums.RefundOrderStatus;
import com.nfu.pettravel.enums.RefundPurpose;
import com.nfu.pettravel.enums.TradeExceptionStatus;
import com.nfu.pettravel.enums.TradeFactStatus;
import com.nfu.pettravel.enums.TradeOperationStatus;
import com.nfu.pettravel.mapper.PaymentAttemptMapper;
import com.nfu.pettravel.mapper.RefundOrderMapper;
import com.nfu.pettravel.mapper.TradeExceptionMapper;
import com.nfu.pettravel.payment.gateway.PaymentGateway.RefundCommand;
import com.nfu.pettravel.service.OrderCancellationService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 核对退款命令和外部事实。仅持有订单锁时写账本，涉及库存时先持有场次锁。
 *
 * @author Codex
 * @date 2026/12/14
 */
@Service
class RefundLedger {
    static final List<String> AUTO_REFUND_EXCEPTIONS = List.of(
            "CAPTURE_AFTER_CLOSE", "DUPLICATE_PAYMENT", "LATE_PAYMENT", "CAPTURE_AFTER_TERMINAL");
    private static final String DEPARTURE_REVIEW = "REFUND_DEPARTURE_REVIEW";
    static final List<String> EVIDENCE_CONFLICTS = List.of(
            "INCOMPATIBLE_REFUND_EVENT", "REFUND_FACT_MISMATCH", "REFUND_EXTERNAL_CONFLICT",
            "REFUND_TERMINAL_CONFLICT", "REFUND_WITHOUT_DISPATCH");
    private static final List<RefundOrderStatus> IN_PROGRESS = List.of(
            RefundOrderStatus.APPROVED, RefundOrderStatus.SUBMITTED, RefundOrderStatus.UNKNOWN);

    private final PaymentService orders;
    private final PaymentAttemptMapper payments;
    private final RefundOrderMapper refunds;
    private final TradeExceptionMapper exceptions;
    private final TradeJobQueue queue;
    private final OrderCancellationService cancellations;
    private final JdbcTemplate jdbc;

    RefundLedger(PaymentService orders, PaymentAttemptMapper payments, RefundOrderMapper refunds,
                 TradeExceptionMapper exceptions, TradeJobQueue queue,
                 OrderCancellationService cancellations, JdbcTemplate jdbc) {
        this.orders = orders;
        this.payments = payments;
        this.refunds = refunds;
        this.exceptions = exceptions;
        this.queue = queue;
        this.cancellations = cancellations;
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public Dispatch prepare(TradeOperation job, boolean resend) {
        AppointmentOrder order = orders.lockOrder(job.getOrderId(), null);
        RefundOrder refund = refunds.selectById(job.getRefundId());
        if (refund != null && (refund.getStatus() == RefundOrderStatus.SUCCEEDED
                || refund.getStatus() == RefundOrderStatus.FAILED)) {
            return new Dispatch(Action.DONE, null, null);
        }

        PaymentAttempt payment = payments.selectById(job.getPaymentId());
        if (order == null || order.getPaymentPolicy() != PaymentPolicy.GATEWAY || payment == null || refund == null
                || !IN_PROGRESS.contains(refund.getStatus()) || !refund.getPaymentId().equals(payment.getId())
                || !sameOriginal(refund, payment) || !job.getOrderId().equals(refund.getOrderId())) {
            return new Dispatch(Action.MANUAL, null, null);
        }
        boolean send = resend || !Boolean.TRUE.equals(job.getMayHaveBeenSent());
        if (send && (!eligibleToSend(order, refund) || hasEvidenceConflict(refund))) {
            return new Dispatch(Action.MANUAL, null, null);
        }

        LocalDateTime now = orders.now();
        if (!queue.markDispatched(job, now)) {
            return new Dispatch(Action.LEASE_LOST, null, null);
        }
        if (send && refund.getStatus() == RefundOrderStatus.APPROVED) {
            // 在外部调用前固化发送意图。进程宕机后先以原商户号向渠道查单。
            update(refund, RefundOrderStatus.SUBMITTED, now);
        }
        RefundCommand command = new RefundCommand(refund.getMerchantRefundNo(), payment.getMerchantPaymentNo(),
                refund.getOrderId(), refund.getAmountMinor(), refund.getCurrency());
        return new Dispatch(send ? Action.SEND : Action.QUERY, command, refund.getProviderAccount());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void markUnknown(TradeOperation job) {
        orders.lockOrder(job.getOrderId(), null);
        jdbc.update("""
                UPDATE refund_order SET status = 'UNKNOWN', update_time_utc = ?
                WHERE id = ? AND order_id = ? AND status IN ('SUBMITTED', 'UNKNOWN')
                  AND EXISTS (
                      SELECT 1 FROM trade_operation WHERE id = ? AND status = 'PROCESSING'
                        AND claim_version = ? AND may_have_been_sent = 1
                  )
                """, orders.now(), job.getRefundId(), job.getOrderId(), job.getId(), job.getClaimVersion());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void apply(TradeFact fact) {
        LocalDateTime now = orders.now();
        RefundOrder identified = findRefund(fact);
        if (identified == null) {
            queue.requireClaimedFact(fact);
            reject(fact, null, "UNMATCHED_REFUND_EVENT", now);
            return;
        }

        // 场次库存与预约流程采用相同锁顺序。只从持久退款流水定位订单。
        cancellations.lockTradeInventory(identified.getOrderId());
        AppointmentOrder order = orders.lockOrder(identified.getOrderId(), null);
        RefundOrder refund = refunds.selectById(identified.getId());
        PaymentAttempt payment = payments.selectById(identified.getPaymentId());
        queue.requireClaimedFact(fact);
        if (!"REFUND".equals(fact.getEventType())) {
            reject(fact, refund, "INCOMPATIBLE_REFUND_EVENT", now);
            return;
        }
        if (order == null || refund == null || payment == null || !sameOriginal(refund, payment)
                || !matches(fact, refund, payment) || hasFactCollision(fact) || hasEvidenceConflict(refund)) {
            reject(fact, refund, "REFUND_FACT_MISMATCH", now);
            return;
        }
        queue.resolveFactRetryReview(fact, TradeAdminService.REFUND_FACT_REVIEW, now);
        if ("NOT_FOUND".equals(fact.getEventStatus()) || "UNKNOWN".equals(fact.getEventStatus())) {
            finish(fact, TradeFactStatus.SUCCEEDED, now, null);
            return;
        }
        if (!commandMayHaveBeenSent(refund.getId())) {
            reject(fact, refund, "REFUND_WITHOUT_DISPATCH", now);
            return;
        }
        if ("ALREADY_REFUNDED".equals(fact.getEventStatus())) {
            reject(fact, refund, "REFUND_EXTERNAL_CONFLICT", now);
            return;
        }
        if (fact.getOccurredAtUtc() == null || fact.getOccurredAtUtc().isBefore(refund.getCreateTimeUtc())
                || fact.getOccurredAtUtc().isBefore(payment.getProviderPaidAtUtc())) {
            reject(fact, refund, "REFUND_FACT_MISMATCH", now);
            return;
        }
        switch (fact.getEventStatus()) {
            case "SUCCEEDED" -> applySuccess(fact, order, refund, now);
            case "FAILED" -> applyFailure(fact, refund, now);
            default -> reject(fact, refund, "INCOMPATIBLE_REFUND_EVENT", now);
        }
    }

    private void applySuccess(TradeFact fact, AppointmentOrder order, RefundOrder refund, LocalDateTime now) {
        if (fact.getProviderRefundNo() == null) {
            reject(fact, refund, "REFUND_FACT_MISMATCH", now);
            return;
        }
        if (refund.getStatus() == RefundOrderStatus.SUCCEEDED
                && Objects.equals(fact.getProviderRefundNo(), refund.getProviderRefundNo())
                && Objects.equals(fact.getOccurredAtUtc(), refund.getProviderRefundedAtUtc())) {
            finish(fact, TradeFactStatus.SUCCEEDED, now, null);
            return;
        }
        if (!IN_PROGRESS.contains(refund.getStatus())) {
            reject(fact, refund, "REFUND_TERMINAL_CONFLICT", now);
            return;
        }
        refund.setProviderRefundNo(fact.getProviderRefundNo());
        refund.setProviderRefundedAtUtc(fact.getOccurredAtUtc());
        update(refund, RefundOrderStatus.SUCCEEDED, now);
        resolveRefundIssues(refund.getId(), now);
        resolveDepartureReview(refund.getId(), now);
        boolean closed = cancellations.closeAfterRefund(order.getId(), refund.getId());
        if (!closed && refund.getPurpose() == RefundPurpose.ORDER_CANCELLATION) {
            if (order.getOrderStatus() == OrderStatus.PAID) {
                // 回滚账本与库存变更。原始资金事实已提交，后续只重放本地事务。
                throw new IllegalStateException("已付订单退款后的关单条件未满足");
            }
            if (order.getOrderStatus() != OrderStatus.CANCELLED) {
                record(refund, fact.getId(), "REFUND_ORDER_STATE_CONFLICT", "fact:" + fact.getId(), now);
            }
        }
        finish(fact, TradeFactStatus.SUCCEEDED, now, null);
    }

    private void applyFailure(TradeFact fact, RefundOrder refund, LocalDateTime now) {
        if (fact.getProviderRefundNo() != null) {
            reject(fact, refund, "REFUND_FACT_MISMATCH", now);
            return;
        }
        if (refund.getStatus() == RefundOrderStatus.FAILED) {
            finish(fact, TradeFactStatus.SUCCEEDED, now, null);
            return;
        }
        if (!IN_PROGRESS.contains(refund.getStatus())) {
            reject(fact, refund, "REFUND_TERMINAL_CONFLICT", now);
            return;
        }
        // 渠道确认拒绝仍冻结订单，解冻需要管理员核对并审计。
        record(refund, fact.getId(), "REFUND_PROVIDER_FAILED", "refund:" + refund.getId(), now);
        update(refund, RefundOrderStatus.FAILED, now);
        resolveDepartureReview(refund.getId(), now);
        finish(fact, TradeFactStatus.SUCCEEDED, now, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void terminalOperation(TradeOperation job, int retries, String code) {
        LocalDateTime now = orders.now();
        if (queue.finishOperation(job, TradeOperationStatus.FAILED, retries, now, now, code)) {
            RefundOrder refund = refunds.selectById(job.getRefundId());
            record(refund, null, code, "operation:" + job.getId(), now);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void terminalFact(TradeFact fact, int retries) {
        LocalDateTime now = orders.now();
        String code = "REFUND_FACT_REVIEW_REQUIRED";
        if (queue.finishFact(fact, TradeFactStatus.FAILED, retries, now, now, code)) {
            record(findRefund(fact), fact.getId(), code, "fact:" + fact.getId(), now);
        }
    }

    List<Long> dueDepartureReviews(int limit) {
        return jdbc.queryForList("""
                SELECT r.id FROM refund_order r JOIN appointment_order o ON o.id = r.order_id
                WHERE r.purpose = 'ORDER_CANCELLATION' AND r.status IN ('APPROVED', 'SUBMITTED', 'UNKNOWN')
                  AND o.order_status = 1 AND o.is_deleted = 0 AND o.session_starts_at <= ?
                  AND NOT EXISTS (
                      SELECT 1 FROM trade_exception x
                      WHERE x.exception_type = ? AND x.dedupe_key = CONCAT('refund:', r.id)
                  )
                ORDER BY o.session_starts_at, r.id LIMIT ?
                """, Long.class, orders.now(), DEPARTURE_REVIEW, limit);
    }

    /** 已到出发时刻的冻结订单仍需主动查单，同时提交一次可审计的人工复核。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean reviewDepartedRefund(long refundId) {
        RefundOrder selected = refunds.selectById(refundId);
        if (selected == null) {
            return false;
        }
        AppointmentOrder order = orders.lockOrder(selected.getOrderId(), null);
        RefundOrder refund = refunds.selectById(refundId);
        LocalDateTime now = orders.now();
        if (order == null || order.getOrderStatus() != OrderStatus.PAID || order.getSessionStartsAt() == null
                || order.getSessionStartsAt().isAfter(now) || refund == null
                || refund.getPurpose() != RefundPurpose.ORDER_CANCELLATION
                || !IN_PROGRESS.contains(refund.getStatus())) {
            return false;
        }
        return record(refund, null, DEPARTURE_REVIEW, "refund:" + refundId, now);
    }

    private RefundOrder findRefund(TradeFact fact) {
        if (fact.getMerchantRefundNo() == null) {
            return null;
        }
        return refunds.selectOne(Wrappers.<RefundOrder>lambdaQuery()
                .eq(RefundOrder::getMerchantRefundNo, fact.getMerchantRefundNo()));
    }

    private static boolean eligibleToSend(AppointmentOrder order, RefundOrder refund) {
        return refund.getPurpose() == RefundPurpose.EXCEPTION_REFUND
                || (order.getOrderStatus() == OrderStatus.PAID
                    && refund.getPaymentId().equals(order.getAppliedPaymentId()));
    }

    private static boolean sameOriginal(RefundOrder refund, PaymentAttempt payment) {
        return payment.getStatus() == PaymentAttemptStatus.SUCCEEDED && payment.getProviderPaymentNo() != null
                && payment.getProviderPaidAtUtc() != null
                && Objects.equals(refund.getOrderId(), payment.getOrderId())
                && Objects.equals(refund.getChannel(), payment.getChannel())
                && Objects.equals(refund.getProviderAccount(), payment.getProviderAccount())
                && Objects.equals(refund.getAmountMinor(), payment.getAmountMinor())
                && Objects.equals(refund.getCurrency(), payment.getCurrency());
    }

    private static boolean matches(TradeFact fact, RefundOrder refund, PaymentAttempt original) {
        boolean inconclusive = "NOT_FOUND".equals(fact.getEventStatus()) || "UNKNOWN".equals(fact.getEventStatus());
        return Objects.equals(fact.getOrderId(), refund.getOrderId())
                && Objects.equals(fact.getChannel(), refund.getChannel())
                && Objects.equals(fact.getProviderAccount(), refund.getProviderAccount())
                && Objects.equals(fact.getAmountMinor(), refund.getAmountMinor())
                && Objects.equals(fact.getCurrency(), refund.getCurrency())
                && Objects.equals(fact.getMerchantPaymentNo(), original.getMerchantPaymentNo())
                && (inconclusive || Objects.equals(fact.getProviderPaymentNo(), original.getProviderPaymentNo()));
    }

    private boolean hasFactCollision(TradeFact fact) {
        return exceptions.exists(Wrappers.<TradeException>lambdaQuery()
                .eq(TradeException::getFactId, fact.getId())
                .eq(TradeException::getExceptionType, "FACT_CONFLICT")
                .ne(TradeException::getStatus, TradeExceptionStatus.RESOLVED));
    }

    private boolean hasEvidenceConflict(RefundOrder refund) {
        return orders.hasConflictingFacts(refund.getOrderId())
                || exceptions.exists(Wrappers.<TradeException>lambdaQuery()
                        .eq(TradeException::getRefundId, refund.getId())
                        .in(TradeException::getExceptionType, EVIDENCE_CONFLICTS)
                        .ne(TradeException::getStatus, TradeExceptionStatus.RESOLVED));
    }

    private boolean commandMayHaveBeenSent(long refundId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM trade_operation
                    WHERE refund_id = ? AND operation_type = 'REFUND_CREATE' AND may_have_been_sent = 1)
                """, Boolean.class, refundId));
    }

    private void resolveRefundIssues(long refundId, LocalDateTime now) {
        exceptions.update(null, Wrappers.<TradeException>lambdaUpdate()
                .eq(TradeException::getRefundId, refundId)
                .in(TradeException::getExceptionType, AUTO_REFUND_EXCEPTIONS)
                .eq(TradeException::getStatus, TradeExceptionStatus.OPEN)
                .set(TradeException::getStatus, TradeExceptionStatus.RESOLVED)
                .set(TradeException::getUpdateTimeUtc, now));
    }

    private void resolveDepartureReview(long refundId, LocalDateTime now) {
        exceptions.update(null, Wrappers.<TradeException>lambdaUpdate()
                .eq(TradeException::getRefundId, refundId)
                .eq(TradeException::getExceptionType, DEPARTURE_REVIEW)
                .eq(TradeException::getStatus, TradeExceptionStatus.MANUAL_REVIEW)
                .set(TradeException::getStatus, TradeExceptionStatus.RESOLVED)
                .set(TradeException::getUpdateTimeUtc, now));
    }

    private void reject(TradeFact fact, RefundOrder refund, String code, LocalDateTime now) {
        record(refund, fact.getId(), code, "fact:" + fact.getId(), now);
        if (refund != null && refund.getStatus() == RefundOrderStatus.SUBMITTED) {
            update(refund, RefundOrderStatus.UNKNOWN, now);
        }
        finish(fact, TradeFactStatus.FAILED, now, code);
    }

    private void finish(TradeFact fact, TradeFactStatus status, LocalDateTime now, String code) {
        if (!queue.finishFact(fact, status, fact.getRetryCount(), now, now, code)) {
            throw new IllegalStateException("退款事实领取代次已变化");
        }
    }

    private void update(RefundOrder refund, RefundOrderStatus status, LocalDateTime now) {
        refund.setStatus(status);
        refund.setUpdateTimeUtc(now);
        if (refunds.updateById(refund) != 1) {
            throw new IllegalStateException("退款流水未更新");
        }
    }

    private boolean record(RefundOrder refund, Long factId, String type, String key, LocalDateTime now) {
        TradeException issue = new TradeException();
        if (refund != null) {
            issue.setOrderId(refund.getOrderId());
            issue.setPaymentId(refund.getPaymentId());
            issue.setRefundId(refund.getId());
            issue.setPreviousStatus(refund.getStatus().name());
        }
        issue.setFactId(factId);
        issue.setExceptionType(type);
        issue.setDedupeKey(key);
        issue.setStatus(TradeExceptionStatus.MANUAL_REVIEW);
        issue.setCreateTimeUtc(now);
        issue.setUpdateTimeUtc(now);
        try {
            return exceptions.insert(issue) == 1;
        } catch (DuplicateKeyException duplicate) {
            if (!exceptions.exists(Wrappers.<TradeException>lambdaQuery()
                    .eq(TradeException::getExceptionType, type).eq(TradeException::getDedupeKey, key))) {
                throw duplicate;
            }
            return false;
        }
    }

    enum Action { SEND, QUERY, DONE, MANUAL, LEASE_LOST }

    record Dispatch(Action action, RefundCommand command, String account) {
    }
}
