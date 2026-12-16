package com.nfu.pettravel.payment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.entity.TradeFact;
import com.nfu.pettravel.entity.TradeOperation;
import com.nfu.pettravel.enums.TradeFactStatus;
import com.nfu.pettravel.enums.TradeOperationStatus;
import com.nfu.pettravel.mapper.TradeFactMapper;
import com.nfu.pettravel.mapper.TradeOperationMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 交易操作和事实都使用持久化租约，只有当前领取代次才能写入处理结果。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Component
class TradeJobQueue {
    static final String CREATE = "PAYMENT_CREATE";
    static final String QUERY = "PAYMENT_QUERY";
    static final String CLOSE = "CLOSE";
    static final String REFUND_CREATE = "REFUND_CREATE";
    private static final List<String> TRADE_OPERATIONS = List.of(CREATE, QUERY, CLOSE, REFUND_CREATE);
    private static final int BATCH_SIZE = 20;
    private static final int LEASE_SECONDS = 30;

    private final TradeOperationMapper operations;
    private final TradeFactMapper facts;
    private final JdbcTemplate jdbc;

    TradeJobQueue(TradeOperationMapper operations, TradeFactMapper facts, JdbcTemplate jdbc) {
        this.operations = operations;
        this.facts = facts;
        this.jdbc = jdbc;
    }

    void enqueue(long orderId, Long paymentId, String type, String key, LocalDateTime now, LocalDateTime due) {
        enqueue(orderId, paymentId, null, type, key, now, due);
    }

    void enqueueRefund(long orderId, long paymentId, long refundId, LocalDateTime now) {
        enqueue(orderId, paymentId, refundId, REFUND_CREATE, "REFUND:" + refundId, now, now);
    }

    private void enqueue(long orderId, Long paymentId, Long refundId, String type, String key,
                         LocalDateTime now, LocalDateTime due) {
        TradeOperation operation = new TradeOperation();
        operation.setOrderId(orderId);
        operation.setPaymentId(paymentId);
        operation.setRefundId(refundId);
        operation.setOperationType(type);
        operation.setOperationKey(key);
        operation.setGeneration(0);
        operation.setStatus(TradeOperationStatus.PENDING);
        operation.setRetryCount(0);
        operation.setNextAttemptAtUtc(due);
        operation.setClaimVersion(0L);
        operation.setMayHaveBeenSent(false);
        operation.setCreateTimeUtc(now);
        operation.setUpdateTimeUtc(now);
        operations.insert(operation);
    }

    List<Long> dueOperations(LocalDateTime now) {
        return operations.selectList(Wrappers.<TradeOperation>lambdaQuery()
                .select(TradeOperation::getId)
                .in(TradeOperation::getOperationType, TRADE_OPERATIONS)
                .and(due -> due
                        .eq(TradeOperation::getStatus, TradeOperationStatus.PENDING)
                        .le(TradeOperation::getNextAttemptAtUtc, now)
                        .or()
                        .eq(TradeOperation::getStatus, TradeOperationStatus.PROCESSING)
                        .le(TradeOperation::getLeaseUntilUtc, now))
                .orderByAsc(TradeOperation::getNextAttemptAtUtc, TradeOperation::getId)
                .last("LIMIT " + BATCH_SIZE)).stream().map(TradeOperation::getId).toList();
    }

    List<Long> dueFacts(LocalDateTime now) {
        return facts.selectList(Wrappers.<TradeFact>lambdaQuery()
                .select(TradeFact::getId)
                .and(due -> due
                        .eq(TradeFact::getStatus, TradeFactStatus.PENDING)
                        .le(TradeFact::getNextAttemptAtUtc, now)
                        .or()
                        .eq(TradeFact::getStatus, TradeFactStatus.PROCESSING)
                        .le(TradeFact::getLeaseUntilUtc, now))
                .orderByAsc(TradeFact::getNextAttemptAtUtc, TradeFact::getId)
                .last("LIMIT " + BATCH_SIZE)).stream().map(TradeFact::getId).toList();
    }

    // 在一次短事务内领取并读取代次。若中途挂起，下一工作线程也不能改写这次已取得的代次。
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED,
            rollbackFor = Exception.class)
    public TradeOperation claimOperation(long id, LocalDateTime now) {
        int affected = jdbc.update("""
                UPDATE trade_operation
                SET status = 'PROCESSING', claim_version = claim_version + 1,
                    lease_until_utc = ?, update_time_utc = ?
                WHERE id = ? AND ((status = 'PENDING' AND next_attempt_at_utc <= ?)
                              OR (status = 'PROCESSING' AND lease_until_utc <= ?))
                """, now.plusSeconds(LEASE_SECONDS), now, id, now, now);
        return affected == 1 ? operations.selectById(id) : null;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED,
            rollbackFor = Exception.class)
    public TradeFact claimFact(long id, LocalDateTime now) {
        int affected = jdbc.update("""
                UPDATE trade_fact_inbox
                SET status = 'PROCESSING', claim_version = claim_version + 1,
                    lease_until_utc = ?, update_time_utc = ?
                WHERE id = ? AND ((status = 'PENDING' AND next_attempt_at_utc <= ?)
                              OR (status = 'PROCESSING' AND lease_until_utc <= ?))
                """, now.plusSeconds(LEASE_SECONDS), now, id, now, now);
        return affected == 1 ? facts.selectById(id) : null;
    }

    boolean markDispatched(TradeOperation job, LocalDateTime now) {
        return jdbc.update("""
                UPDATE trade_operation SET may_have_been_sent = 1, update_time_utc = ?
                WHERE id = ? AND status = 'PROCESSING' AND claim_version = ?
                  AND lease_until_utc > ?
                """, now, job.getId(), job.getClaimVersion(), now) == 1;
    }

    boolean finishOperation(TradeOperation job, TradeOperationStatus status, int retries,
                            LocalDateTime due, LocalDateTime now, String errorCode) {
        return jdbc.update("""
                UPDATE trade_operation
                SET status = ?, retry_count = ?, next_attempt_at_utc = ?, update_time_utc = ?,
                    last_error_code = ?, lease_until_utc = NULL
                WHERE id = ? AND status = 'PROCESSING' AND claim_version = ?
                """, status.name(), retries, due, now, errorCode, job.getId(), job.getClaimVersion()) == 1;
    }

    void requireClaimedFact(TradeFact fact) {
        boolean current = !jdbc.queryForList("""
                SELECT id FROM trade_fact_inbox
                WHERE id = ? AND status = 'PROCESSING' AND claim_version = ?
                FOR UPDATE
                """, Long.class, fact.getId(), fact.getClaimVersion()).isEmpty();
        if (!current) {
            throw new IllegalStateException("交易事实领取代次已变化");
        }
    }

    // 仅在同一事务核对原事实后清理此事实的技术性复核，其他冲突仍由原条件拦截。
    void resolveFactRetryReview(TradeFact fact, String exceptionType, LocalDateTime now) {
        jdbc.update("""
                UPDATE trade_exception SET status = 'RESOLVED', update_time_utc = ?
                WHERE fact_id = ? AND exception_type = ? AND status = 'MANUAL_REVIEW'
                """, now, fact.getId(), exceptionType);
    }

    boolean finishFact(TradeFact fact, TradeFactStatus status, int retries, LocalDateTime due,
                       LocalDateTime now, String errorCode) {
        return jdbc.update("""
                UPDATE trade_fact_inbox
                SET status = ?, retry_count = ?, next_attempt_at_utc = ?, update_time_utc = ?,
                    last_error_code = ?, lease_until_utc = NULL
                WHERE id = ? AND status = 'PROCESSING' AND claim_version = ?
                """, status.name(), retries, due, now, errorCode, fact.getId(), fact.getClaimVersion()) == 1;
    }
}
