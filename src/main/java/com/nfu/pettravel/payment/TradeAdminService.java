package com.nfu.pettravel.payment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.PaymentAttempt;
import com.nfu.pettravel.entity.RefundOrder;
import com.nfu.pettravel.entity.TradeException;
import com.nfu.pettravel.entity.TradeFact;
import com.nfu.pettravel.entity.TradeOperation;
import com.nfu.pettravel.enums.PaymentAttemptStatus;
import com.nfu.pettravel.enums.RefundOrderStatus;
import com.nfu.pettravel.enums.RefundPurpose;
import com.nfu.pettravel.enums.TradeExceptionStatus;
import com.nfu.pettravel.enums.TradeFactStatus;
import com.nfu.pettravel.enums.TradeOperationStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.PaymentAttemptMapper;
import com.nfu.pettravel.mapper.RefundOrderMapper;
import com.nfu.pettravel.mapper.TradeExceptionMapper;
import com.nfu.pettravel.mapper.TradeFactMapper;
import com.nfu.pettravel.mapper.TradeOperationMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 查询脱敏交易账本，按原有渠道命令和不可变事实重试可恢复任务。
 *
 * @author Codex
 * @date 2026/12/14
 */
@Service
public class TradeAdminService {
    private static final int PAGE_SIZE = 30;
    private static final String PAGE_LIMIT = "LIMIT " + (PAGE_SIZE + 1);
    static final String PAYMENT_FACT_REVIEW = "PAYMENT_FACT_REVIEW_REQUIRED";
    static final String REFUND_FACT_REVIEW = "REFUND_FACT_REVIEW_REQUIRED";
    private static final String UNCERTAIN = "GATEWAY_RESULT_UNCERTAIN";
    private static final Set<String> CLOSE_RETRY_CODES = Set.of(UNCERTAIN, "GATEWAY_CLOSE_PENDING",
            "CLOSE_FACT_REVIEW_REQUIRED", "CLOSE_AWAITS_REFUND");
    private static final Set<String> TRUSTED_SOURCES = Set.of("WEBHOOK", "COMMAND", "QUERY");

    private final PaymentAttemptMapper payments;
    private final RefundOrderMapper refunds;
    private final TradeExceptionMapper exceptions;
    private final TradeOperationMapper operations;
    private final TradeFactMapper facts;
    private final PaymentService paymentService;
    private final TradeAudit audit;
    private final JdbcTemplate jdbc;

    TradeAdminService(PaymentAttemptMapper payments, RefundOrderMapper refunds, TradeExceptionMapper exceptions,
                      TradeOperationMapper operations, TradeFactMapper facts,
                      PaymentService paymentService, TradeAudit audit, JdbcTemplate jdbc) {
        this.payments = payments;
        this.refunds = refunds;
        this.exceptions = exceptions;
        this.operations = operations;
        this.facts = facts;
        this.paymentService = paymentService;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    public Page<PaymentItem> payments(Long before, Long orderId, PaymentAttemptStatus status) {
        List<PaymentAttempt> rows = payments.selectList(Wrappers.<PaymentAttempt>lambdaQuery()
                .lt(before != null, PaymentAttempt::getId, before)
                .eq(orderId != null, PaymentAttempt::getOrderId, orderId)
                .eq(status != null, PaymentAttempt::getStatus, status)
                .orderByDesc(PaymentAttempt::getId).last(PAGE_LIMIT));
        return page(rows, PaymentAttempt::getId, row -> new PaymentItem(id(row.getId()), id(row.getOrderId()),
                row.getMerchantPaymentNo(), row.getProviderPaymentNo(), row.getChannel(), row.getAmountMinor(),
                row.getCurrency(), row.getStatus(), utc(row.getCreateTimeUtc()), utc(row.getProviderPaidAtUtc())));
    }

    public Page<RefundItem> refunds(Long before, Long orderId, RefundOrderStatus status) {
        List<RefundOrder> rows = refunds.selectList(Wrappers.<RefundOrder>lambdaQuery()
                .lt(before != null, RefundOrder::getId, before)
                .eq(orderId != null, RefundOrder::getOrderId, orderId)
                .eq(status != null, RefundOrder::getStatus, status)
                .orderByDesc(RefundOrder::getId).last(PAGE_LIMIT));
        return page(rows, RefundOrder::getId, row -> new RefundItem(id(row.getId()), id(row.getOrderId()),
                id(row.getPaymentId()), row.getMerchantRefundNo(), row.getProviderRefundNo(), row.getChannel(),
                row.getAmountMinor(), row.getCurrency(), row.getStatus(), row.getPurpose(), row.getReasonCode(),
                utc(row.getCreateTimeUtc()), utc(row.getReviewedAtUtc()), utc(row.getProviderRefundedAtUtc()),
                utc(row.getUnfrozenAtUtc())));
    }

    public Page<ExceptionItem> exceptions(Long before, Long orderId, TradeExceptionStatus status) {
        List<TradeException> rows = exceptions.selectList(Wrappers.<TradeException>lambdaQuery()
                .lt(before != null, TradeException::getId, before)
                .eq(orderId != null, TradeException::getOrderId, orderId)
                .eq(status != null, TradeException::getStatus, status)
                .orderByDesc(TradeException::getId).last(PAGE_LIMIT));
        List<Long> factIds = rows.stream().filter(TradeAdminService::isFactReview)
                .map(TradeException::getFactId).distinct().toList();
        Map<Long, TradeFact> retryCandidates = factIds.isEmpty() ? Map.of()
                : facts.selectList(Wrappers.<TradeFact>lambdaQuery().in(TradeFact::getId, factIds))
                        .stream().filter(TradeAdminService::canRetryFact)
                        .collect(Collectors.toMap(TradeFact::getId, Function.identity()));
        Set<Long> disputed = factIds.isEmpty() ? Set.of()
                : exceptions.selectList(Wrappers.<TradeException>lambdaQuery()
                        .select(TradeException::getFactId).in(TradeException::getFactId, factIds)
                        .ne(TradeException::getStatus, TradeExceptionStatus.RESOLVED)
                        .notIn(TradeException::getExceptionType, PAYMENT_FACT_REVIEW, REFUND_FACT_REVIEW))
                        .stream().map(TradeException::getFactId).collect(Collectors.toSet());
        return page(rows, TradeException::getId, row -> new ExceptionItem(id(row.getId()), id(row.getOrderId()),
                id(row.getPaymentId()), id(row.getRefundId()), id(row.getFactId()),
                factRetryable(row, row.getFactId() == null ? null : retryCandidates.get(row.getFactId()), disputed),
                row.getExceptionType(),
                row.getStatus(), utc(row.getCreateTimeUtc())));
    }

    public Page<OperationItem> operations(Long before, Long orderId, TradeOperationStatus status) {
        List<TradeOperation> rows = operations.selectList(Wrappers.<TradeOperation>lambdaQuery()
                .lt(before != null, TradeOperation::getId, before)
                .eq(orderId != null, TradeOperation::getOrderId, orderId)
                .eq(status != null, TradeOperation::getStatus, status)
                .and(status == null, filter -> filter.eq(TradeOperation::getStatus, TradeOperationStatus.FAILED)
                        .or(close -> close.eq(TradeOperation::getOperationType, TradeJobQueue.CLOSE)
                                .eq(TradeOperation::getStatus, TradeOperationStatus.SUCCEEDED)
                                .eq(TradeOperation::getLastErrorCode, PaymentLedger.CLOSE_LOCAL_REVIEW)))
                .orderByDesc(TradeOperation::getId).last(PAGE_LIMIT));
        return page(rows, TradeOperation::getId, row -> new OperationItem(id(row.getId()), id(row.getOrderId()),
                id(row.getPaymentId()), id(row.getRefundId()), row.getOperationType(), row.getStatus(),
                row.getLastErrorCode(), row.getRetryCount(), canRetryOperation(row),
                utc(row.getCreateTimeUtc()), utc(row.getNextAttemptAtUtc())));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void retryOperation(long actorId, long operationId) {
        TradeOperation job = operations.selectById(operationId);
        if (job == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND, "交易任务不存在");
        }
        if (!canRetryOperation(job) || paymentService.hasConflictingFacts(job.getOrderId())
                || hasRefundConflict(job.getRefundId())) {
            throw retryConflict();
        }
        LocalDateTime now = paymentService.now();
        // 保留命令与已发送标记；已确认关单只重新安排本地处置，不丢失渠道证明。
        TradeOperationStatus scheduled = confirmedClose(job) ? TradeOperationStatus.SUCCEEDED
                : TradeOperationStatus.PENDING;
        int changed = jdbc.update("""
                UPDATE trade_operation
                SET status = ?, claim_version = claim_version + 1, retry_count = 0,
                    next_attempt_at_utc = ?, lease_until_utc = NULL, last_error_code = NULL, update_time_utc = ?
                WHERE id = ? AND status = ? AND claim_version = ? AND retry_count = ? AND last_error_code = ?
                """, scheduled.name(), now, now, job.getId(), job.getStatus().name(), job.getClaimVersion(),
                job.getRetryCount(), job.getLastErrorCode());
        if (changed != 1) {
            throw retryConflict();
        }
        audit.record(actorId, job.getOrderId(), job.getId(), "TRADE_OPERATION_RETRY", job.getLastErrorCode(), now);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void retryFact(long actorId, long factId) {
        TradeFact fact = facts.selectOne(Wrappers.<TradeFact>lambdaQuery()
                .eq(TradeFact::getId, factId).last("FOR UPDATE"));
        if (fact == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND, "交易事实不存在");
        }
        if (!canRetryFact(fact)) {
            throw retryConflict();
        }
        List<TradeException> issues = exceptions.selectList(Wrappers.<TradeException>lambdaQuery()
                .eq(TradeException::getFactId, factId).ne(TradeException::getStatus, TradeExceptionStatus.RESOLVED));
        TradeException review = issues.stream().filter(TradeAdminService::isFactReview)
                .filter(issue -> Objects.equals(issue.getOrderId(), fact.getOrderId())
                        && issue.getExceptionType().equals(fact.getLastErrorCode()))
                .findFirst().orElseThrow(TradeAdminService::retryConflict);
        if (issues.stream().anyMatch(issue -> !isFactReview(issue))) {
            throw retryConflict();
        }
        LocalDateTime now = paymentService.now();
        // 只更新调度元数据，仍由账本按验签事实、订单锁和领取代次执行原有校验。
        int changed = jdbc.update("""
                UPDATE trade_fact_inbox
                SET status = 'PENDING', claim_version = claim_version + 1, retry_count = 0,
                    next_attempt_at_utc = ?, lease_until_utc = NULL, update_time_utc = ?
                WHERE id = ? AND status = 'FAILED' AND claim_version = ? AND last_error_code = ?
                """, now, now, fact.getId(), fact.getClaimVersion(), fact.getLastErrorCode());
        if (changed != 1) {
            throw retryConflict();
        }
        audit.record(actorId, review.getOrderId(), fact.getId(), "TRADE_FACT_RETRY", fact.getLastErrorCode(), now);
    }

    private boolean hasRefundConflict(Long refundId) {
        return refundId != null && exceptions.exists(Wrappers.<TradeException>lambdaQuery()
                .eq(TradeException::getRefundId, refundId)
                .ne(TradeException::getStatus, TradeExceptionStatus.RESOLVED)
                .in(TradeException::getExceptionType, RefundLedger.EVIDENCE_CONFLICTS));
    }

    private static boolean canRetryOperation(TradeOperation job) {
        if (confirmedClose(job)) {
            return true;
        }
        String code = job.getLastErrorCode();
        if (job.getStatus() != TradeOperationStatus.FAILED || code == null) {
            return false;
        }
        return switch (job.getOperationType()) {
            case TradeJobQueue.CREATE, TradeJobQueue.QUERY -> UNCERTAIN.equals(code);
            case TradeJobQueue.CLOSE -> CLOSE_RETRY_CODES.contains(code);
            case TradeJobQueue.REFUND_CREATE -> "REFUND_GATEWAY_RESULT_UNKNOWN".equals(code);
            default -> false;
        };
    }

    private static boolean confirmedClose(TradeOperation job) {
        return TradeJobQueue.CLOSE.equals(job.getOperationType())
                && job.getStatus() == TradeOperationStatus.SUCCEEDED
                && PaymentLedger.CLOSE_LOCAL_REVIEW.equals(job.getLastErrorCode());
    }

    private static boolean canRetryFact(TradeFact fact) {
        return fact.getStatus() == TradeFactStatus.FAILED && fact.getOrderId() != null && fact.getOrderId() > 0
                && TRUSTED_SOURCES.contains(fact.getSource()) && PaymentService.CHANNEL.equals(fact.getChannel())
                && (PAYMENT_FACT_REVIEW.equals(fact.getLastErrorCode()) && "PAYMENT".equals(fact.getEventType())
                    || REFUND_FACT_REVIEW.equals(fact.getLastErrorCode()) && "REFUND".equals(fact.getEventType()));
    }

    private static boolean isFactReview(TradeException issue) {
        return issue.getFactId() != null && issue.getStatus() == TradeExceptionStatus.MANUAL_REVIEW
                && (PAYMENT_FACT_REVIEW.equals(issue.getExceptionType())
                    || REFUND_FACT_REVIEW.equals(issue.getExceptionType()));
    }

    private static boolean factRetryable(TradeException row, TradeFact fact, Set<Long> disputed) {
        return isFactReview(row) && fact != null && !disputed.contains(row.getFactId())
                && Objects.equals(row.getOrderId(), fact.getOrderId())
                && row.getExceptionType().equals(fact.getLastErrorCode());
    }

    private static BusinessException retryConflict() {
        return new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "交易状态已更新或需要核对原始证据");
    }

    private static <T, R> Page<R> page(List<T> rows, Function<T, Long> key, Function<T, R> toItem) {
        List<R> items = rows.stream().limit(PAGE_SIZE).map(toItem).toList();
        String next = rows.size() > PAGE_SIZE ? id(key.apply(rows.get(PAGE_SIZE - 1))) : null;
        return new Page<>(items, next);
    }

    private static String id(Long value) {
        return value == null ? null : value.toString();
    }

    private static Instant utc(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    public record Page<T>(List<T> items, String nextBefore) {
    }

    public record PaymentItem(String id, String orderId, String merchantPaymentNo, String providerPaymentNo,
                              String channel, Long amountMinor, String currency, PaymentAttemptStatus status,
                              Instant createTimeUtc, Instant providerPaidAtUtc) {
    }

    public record RefundItem(String id, String orderId, String paymentId, String merchantRefundNo,
                             String providerRefundNo, String channel, Long amountMinor, String currency,
                             RefundOrderStatus status, RefundPurpose purpose, String reasonCode,
                             Instant createTimeUtc, Instant reviewedAtUtc, Instant providerRefundedAtUtc,
                             Instant unfrozenAtUtc) {
    }

    public record ExceptionItem(String id, String orderId, String paymentId, String refundId, String factId,
                                boolean factRetryable, String exceptionType, TradeExceptionStatus status,
                                Instant createTimeUtc) {
    }

    public record OperationItem(String id, String orderId, String paymentId, String refundId, String operationType,
                                TradeOperationStatus status, String lastErrorCode, Integer retryCount,
                                boolean retryable, Instant createTimeUtc, Instant nextAttemptAtUtc) {
    }
}
