package com.nfu.pettravel.payment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.entity.PaymentAttempt;
import com.nfu.pettravel.entity.TradeException;
import com.nfu.pettravel.entity.TradeFact;
import com.nfu.pettravel.entity.TradeOperation;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.PaymentAttemptStatus;
import com.nfu.pettravel.enums.PaymentPolicy;
import com.nfu.pettravel.enums.TradeExceptionStatus;
import com.nfu.pettravel.enums.TradeFactStatus;
import com.nfu.pettravel.enums.TradeOperationStatus;
import com.nfu.pettravel.mapper.PaymentAttemptMapper;
import com.nfu.pettravel.mapper.TradeExceptionMapper;
import com.nfu.pettravel.mapper.TradeOperationMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 应用已持久化的网关事实。所有订单和账本状态变更都与同一个订单锁竞争。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Service
class PaymentLedger {
    static final String CLOSE_LOCAL_REVIEW = "CLOSE_LOCAL_REVIEW";
    private final PaymentService service;
    private final PaymentAttemptMapper payments;
    private final TradeOperationMapper operations;
    private final TradeExceptionMapper exceptions;
    private final TradeJobQueue queue;
    private final JdbcTemplate jdbc;

    PaymentLedger(PaymentService service, PaymentAttemptMapper payments, TradeOperationMapper operations,
                  TradeExceptionMapper exceptions, TradeJobQueue queue, JdbcTemplate jdbc) {
        this.service = service;
        this.payments = payments;
        this.operations = operations;
        this.exceptions = exceptions;
        this.queue = queue;
        this.jdbc = jdbc;
    }

    /**
     * 提交可能发出命令的标记后才向网关发送。关单意图一旦取得订单锁，禁止新的创建命令发送。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public Dispatch prepare(TradeOperation job) {
        AppointmentOrder order = service.lockOrder(job.getOrderId(), null);
        LocalDateTime now = service.now();
        if (order == null || order.getPaymentPolicy() != PaymentPolicy.GATEWAY) {
            return new Dispatch(Action.DONE, null);
        }
        if (TradeJobQueue.CLOSE.equals(job.getOperationType())) {
            return prepareClose(job, order, now);
        }
        PaymentAttempt attempt = payments.selectById(job.getPaymentId());
        if (attempt == null || !PaymentService.ACTIVE.contains(attempt.getStatus())) {
            return new Dispatch(Action.DONE, null);
        }
        if (TradeJobQueue.CREATE.equals(job.getOperationType())) {
            if (attempt.getStatus() == PaymentAttemptStatus.OPEN
                    || order.getOrderStatus() != OrderStatus.WAIT_PAY || service.hasCloseIntent(order.getId())
                    || service.hasConflictingFacts(order.getId())
                    || !now.isBefore(order.getPaymentDeadlineAtUtc())) {
                return new Dispatch(Action.DONE, null);
            }
            return queue.markDispatched(job, now)
                    ? new Dispatch(Boolean.TRUE.equals(job.getMayHaveBeenSent()) ? Action.FIND_OR_CREATE : Action.CREATE, attempt)
                    : new Dispatch(Action.LEASE_LOST, null);
        }
        if (service.hasCloseIntent(order.getId()) || attempt.getStatus() == PaymentAttemptStatus.CREATE_PENDING) {
            return new Dispatch(Action.DONE, null);
        }
        return queue.markDispatched(job, now)
                ? new Dispatch(Action.QUERY, attempt)
                : new Dispatch(Action.LEASE_LOST, null);
    }

    private Dispatch prepareClose(TradeOperation job, AppointmentOrder order, LocalDateTime now) {
        if (order.getOrderStatus() != OrderStatus.WAIT_PAY) {
            return new Dispatch(Action.DONE, null);
        }
        if (service.hasConflictingFacts(order.getId())) {
            return new Dispatch(Action.CAPTURE_HELD, null);
        }
        PaymentAttempt active = payments.selectOne(Wrappers.<PaymentAttempt>lambdaQuery()
                .eq(PaymentAttempt::getOrderId, order.getId())
                .in(PaymentAttempt::getStatus, PaymentService.ACTIVE));
        if (active == null) {
            Action state = hasUnrefundedCapture(order.getId()) ? Action.REFUND_PENDING : Action.CLOSE_CONFIRMED;
            return new Dispatch(state, null);
        }
        // 已有另一笔扣款在走退款时，仍需关闭本笔可能继续扣款的商户号。
        // 即使没有发送标记也向网关关闭商户号。网关的关闭终态能阻止迟到创建。
        return queue.markDispatched(job, now)
                ? new Dispatch(Action.CLOSE, active)
                : new Dispatch(Action.LEASE_LOST, null);
    }

    private boolean hasUnrefundedCapture(long orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM payment_attempt p
                    WHERE p.order_id = ? AND p.status = 'SUCCEEDED'
                      AND NOT EXISTS (
                          SELECT 1 FROM refund_order r
                          WHERE r.payment_id = p.id AND r.status = 'SUCCEEDED'
                      )
                )
                """, Boolean.class, orderId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void markUnknown(TradeOperation job, long paymentId) {
        service.lockOrder(job.getOrderId(), null);
        jdbc.update("""
                UPDATE payment_attempt SET status = 'UNKNOWN', update_time_utc = ?
                WHERE id = ? AND order_id = ? AND status IN ('CREATE_PENDING','OPEN','UNKNOWN')
                  AND EXISTS (
                      SELECT 1 FROM trade_operation WHERE id = ? AND status = 'PROCESSING' AND claim_version = ?
                  )
                """, service.now(), paymentId, job.getOrderId(), job.getId(), job.getClaimVersion());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void apply(TradeFact fact) {
        LocalDateTime now = service.now();
        if (!"PAYMENT".equals(fact.getEventType()) || fact.getMerchantPaymentNo() == null) {
            reject(fact, null, "INCOMPATIBLE_PAYMENT_EVENT", now);
            return;
        }
        PaymentAttempt identified = payments.selectOne(Wrappers.<PaymentAttempt>lambdaQuery()
                .eq(PaymentAttempt::getMerchantPaymentNo, fact.getMerchantPaymentNo()));
        if (identified == null) {
            reject(fact, null, "UNMATCHED_PAYMENT_EVENT", now);
            return;
        }
        AppointmentOrder order = service.lockOrder(identified.getOrderId(), null);
        PaymentAttempt current = payments.selectById(identified.getId());
        // 与同事件异文的登记串行。先取订单行锁，保持关单与事实应用的锁顺序一致。
        queue.requireClaimedFact(fact);
        if (order == null || current == null || !matches(fact, current)) {
            reject(fact, current, "PAYMENT_FACT_MISMATCH", now);
            return;
        }
        if (exceptions.exists(Wrappers.<TradeException>lambdaQuery()
                .eq(TradeException::getFactId, fact.getId())
                .eq(TradeException::getExceptionType, "FACT_CONFLICT")
                .ne(TradeException::getStatus, TradeExceptionStatus.RESOLVED))) {
            reject(fact, current, "PAYMENT_FACT_MISMATCH", now);
            return;
        }

        queue.resolveFactRetryReview(fact, TradeAdminService.PAYMENT_FACT_REVIEW, now);
        switch (fact.getEventStatus()) {
            case "SUCCEEDED" -> capture(fact, order, current, now);
            case "OPEN" -> open(fact, current, now);
            case "CLOSED" -> noCapture(fact, current, PaymentAttemptStatus.CLOSED, now);
            case "FAILED" -> noCapture(fact, current, PaymentAttemptStatus.FAILED, now);
            case "UNKNOWN", "NOT_FOUND" -> finishFact(fact, TradeFactStatus.SUCCEEDED, now, null);
            default -> reject(fact, current, "INCOMPATIBLE_PAYMENT_STATUS", now);
        }
    }

    private boolean matches(TradeFact fact, PaymentAttempt attempt) {
        boolean inconclusive = "NOT_FOUND".equals(fact.getEventStatus()) || "UNKNOWN".equals(fact.getEventStatus());
        return PaymentService.CHANNEL.equals(fact.getChannel())
                && Objects.equals(fact.getProviderAccount(), attempt.getProviderAccount())
                && Objects.equals(fact.getOrderId(), attempt.getOrderId())
                && Objects.equals(fact.getAmountMinor(), attempt.getAmountMinor())
                && Objects.equals(fact.getCurrency(), attempt.getCurrency())
                && (inconclusive || attempt.getProviderPaymentNo() == null
                    || Objects.equals(attempt.getProviderPaymentNo(), fact.getProviderPaymentNo()));
    }

    private void capture(TradeFact fact, AppointmentOrder order, PaymentAttempt payment, LocalDateTime now) {
        if (fact.getProviderPaymentNo() == null || fact.getOccurredAtUtc() == null) {
            reject(fact, payment, "PAYMENT_CAPTURE_MISSING_EVIDENCE", now);
            return;
        }
        if (payment.getStatus() == PaymentAttemptStatus.SUCCEEDED) {
            if (Objects.equals(payment.getProviderPaidAtUtc(), fact.getOccurredAtUtc())) {
                finishFact(fact, TradeFactStatus.SUCCEEDED, now, null);
            } else {
                reject(fact, payment, "CONFLICTING_CAPTURE_TIME", now);
            }
            return;
        }

        PaymentAttemptStatus prior = payment.getStatus();
        boolean conflicting = service.hasConflictingFacts(order.getId());
        setStatus(payment, PaymentAttemptStatus.SUCCEEDED, fact, now);
        int changed = 0;
        // 网关证实的扣款时刻才参与截止比较。关单意图本身不否决按时付款。
        if (PaymentService.ACTIVE.contains(prior) && !conflicting
                && order.getOrderStatus() == OrderStatus.WAIT_PAY
                && !fact.getOccurredAtUtc().isBefore(payment.getCreateTimeUtc())) {
            changed = jdbc.update("""
                    UPDATE appointment_order
                    SET order_status = 1, applied_payment_id = ?, pay_time = ?, update_time = CURRENT_TIMESTAMP
                    WHERE id = ? AND is_deleted = 0 AND order_status = 0 AND payment_policy = 'GATEWAY'
                      AND applied_payment_id IS NULL AND payment_deadline_at_utc > ?
                    """, payment.getId(), service.legacyLocalTime(fact.getOccurredAtUtc()),
                    order.getId(), fact.getOccurredAtUtc());
        }
        if (changed != 1) {
            // 先记真实扣款，永久阻止无资金依据的关单；C 阶段按该笔流水建立异常退款。
            String type = conflicting ? "CAPTURE_WITH_CONFLICT" : captureException(order, payment, prior, fact);
            TradeExceptionStatus state = conflicting || "CAPTURE_BEFORE_INTENT".equals(type)
                    ? TradeExceptionStatus.MANUAL_REVIEW : TradeExceptionStatus.OPEN;
            exception(order.getId(), payment.getId(), fact.getId(), type,
                    "payment:" + payment.getId(), prior.name(), state, now);
        }
        finishFact(fact, TradeFactStatus.SUCCEEDED, now, null);
    }

    private String captureException(AppointmentOrder order, PaymentAttempt payment,
                                    PaymentAttemptStatus prior, TradeFact fact) {
        if (order.getOrderStatus() == OrderStatus.CANCELLED) {
            return "CAPTURE_AFTER_CLOSE";
        }
        if (order.getAppliedPaymentId() != null) {
            return "DUPLICATE_PAYMENT";
        }
        if (fact.getOccurredAtUtc().isBefore(payment.getCreateTimeUtc())) {
            return "CAPTURE_BEFORE_INTENT";
        }
        return PaymentService.ACTIVE.contains(prior) ? "LATE_PAYMENT" : "CAPTURE_AFTER_TERMINAL";
    }

    private void open(TradeFact fact, PaymentAttempt payment, LocalDateTime now) {
        if (fact.getProviderPaymentNo() == null) {
            reject(fact, payment, "PAYMENT_OPEN_MISSING_PROVIDER_ID", now);
            return;
        }
        if (PaymentService.ACTIVE.contains(payment.getStatus())) {
            setStatus(payment, PaymentAttemptStatus.OPEN, fact, now);
            String key = "QUERY:" + payment.getId();
            if (!operations.exists(Wrappers.<TradeOperation>lambdaQuery().eq(TradeOperation::getOperationKey, key))) {
                queue.enqueue(payment.getOrderId(), payment.getId(), TradeJobQueue.QUERY, key, now, now.plusSeconds(5));
            }
        }
        finishFact(fact, TradeFactStatus.SUCCEEDED, now, null);
    }

    private void noCapture(TradeFact fact, PaymentAttempt payment, PaymentAttemptStatus status, LocalDateTime now) {
        if (PaymentService.ACTIVE.contains(payment.getStatus())
                || status == PaymentAttemptStatus.CLOSED && payment.getStatus() == PaymentAttemptStatus.FAILED) {
            setStatus(payment, status, fact, now);
        }
        finishFact(fact, TradeFactStatus.SUCCEEDED, now, null);
    }

    private void setStatus(PaymentAttempt payment, PaymentAttemptStatus status, TradeFact fact, LocalDateTime now) {
        payment.setStatus(status);
        if (fact.getProviderPaymentNo() != null) {
            payment.setProviderPaymentNo(fact.getProviderPaymentNo());
        }
        if (status == PaymentAttemptStatus.SUCCEEDED) {
            payment.setProviderPaidAtUtc(fact.getOccurredAtUtc());
        }
        payment.setUpdateTimeUtc(now);
        payments.updateById(payment);
    }

    private void reject(TradeFact fact, PaymentAttempt payment, String code, LocalDateTime now) {
        exception(payment == null ? null : payment.getOrderId(), payment == null ? null : payment.getId(),
                fact.getId(), code, "fact:" + fact.getId(), null, TradeExceptionStatus.MANUAL_REVIEW, now);
        finishFact(fact, TradeFactStatus.FAILED, now, code);
    }

    private void finishFact(TradeFact fact, TradeFactStatus status, LocalDateTime now, String code) {
        if (!queue.finishFact(fact, status, fact.getRetryCount(), now, now, code)) {
            // 旧领取者不能覆盖新领取者的处理状态或应用订单变更。
            throw new IllegalStateException("支付事实领取代次已变化");
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean terminalOperation(TradeOperation job, int retries, String code) {
        LocalDateTime now = service.now();
        if (!queue.finishOperation(job, TradeOperationStatus.FAILED, retries, now, now, code)) {
            return false;
        }
        exception(job.getOrderId(), job.getPaymentId(), null, code, "operation:" + job.getId(), null,
                TradeExceptionStatus.MANUAL_REVIEW, now);
        return true;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean terminalFact(TradeFact fact, int retries, String code) {
        LocalDateTime now = service.now();
        if (!queue.finishFact(fact, TradeFactStatus.FAILED, retries, now, now, code)) {
            return false;
        }
        PaymentAttempt payment = fact.getMerchantPaymentNo() == null ? null : payments.selectOne(
                Wrappers.<PaymentAttempt>lambdaQuery()
                        .eq(PaymentAttempt::getMerchantPaymentNo, fact.getMerchantPaymentNo())
                        .eq(PaymentAttempt::getProviderAccount, fact.getProviderAccount())
                        .eq(PaymentAttempt::getChannel, fact.getChannel()));
        exception(payment == null ? null : payment.getOrderId(), payment == null ? null : payment.getId(),
                fact.getId(), code, "fact:" + fact.getId(), null, TradeExceptionStatus.MANUAL_REVIEW, now);
        return true;
    }

    /** 推迟本地库存释放，保留已经持久化的渠道关单成功证据。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean deferConfirmedClose(long jobId, long orderId, int previousRetries,
                                       LocalDateTime due, boolean manual) {
        LocalDateTime now = service.now();
        String code = manual ? CLOSE_LOCAL_REVIEW : "CLOSE_LOCAL_RETRY";
        int changed = jdbc.update("""
                UPDATE trade_operation
                SET retry_count = retry_count + 1, next_attempt_at_utc = ?, update_time_utc = ?, last_error_code = ?
                WHERE id = ? AND order_id = ? AND status = 'SUCCEEDED' AND retry_count = ?
                """, due, now, code, jobId, orderId, previousRetries);
        if (changed == 1 && manual) {
            exception(orderId, null, null, code, "operation:" + jobId, null, TradeExceptionStatus.MANUAL_REVIEW, now);
        }
        return changed == 1;
    }

    private void exception(Long orderId, Long paymentId, Long factId, String type, String key,
                           String prior, TradeExceptionStatus status, LocalDateTime now) {
        TradeException exception = new TradeException();
        exception.setOrderId(orderId);
        exception.setPaymentId(paymentId);
        exception.setFactId(factId);
        exception.setExceptionType(type);
        exception.setDedupeKey(key);
        exception.setPreviousStatus(prior);
        exception.setStatus(status);
        exception.setCreateTimeUtc(now);
        exception.setUpdateTimeUtc(now);
        try {
            exceptions.insert(exception);
        } catch (DuplicateKeyException duplicate) {
            // 相同事实或命令已登记过。订单日志仍由流水和持久化事实保留。
        }
    }

    enum Action { CREATE, FIND_OR_CREATE, QUERY, CLOSE, CLOSE_CONFIRMED, CAPTURE_HELD, REFUND_PENDING, DONE, LEASE_LOST }

    record Dispatch(Action action, PaymentAttempt attempt) {
    }
}
