package com.nfu.pettravel.payment;

import com.nfu.pettravel.entity.PaymentAttempt;
import com.nfu.pettravel.entity.TradeFact;
import com.nfu.pettravel.entity.TradeOperation;
import com.nfu.pettravel.enums.TradeFactStatus;
import com.nfu.pettravel.enums.TradeOperationStatus;
import com.nfu.pettravel.payment.gateway.PaymentGateway;
import com.nfu.pettravel.payment.gateway.PaymentGateway.Observation;
import com.nfu.pettravel.payment.gateway.PaymentGateway.PaymentCommand;
import com.nfu.pettravel.service.OrderCancellationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 执行已提交的支付命令、消费网关事实、续跑已确认关单。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Component
@Slf4j
public class PaymentWorker {
    private static final int MAX_RETRIES = 8;
    private static final int POLL_SECONDS = 5;
    private static final int ORDER_BATCH_SIZE = 20;
    private static final String CLOSE_TIMEOUT = "CLOSE_TIMEOUT:";
    private static final List<String> FINAL_GATEWAY_STATES = List.of("SUCCEEDED", "CLOSED");

    private final PaymentService service;
    private final TradeJobQueue queue;
    private final PaymentLedger ledger;
    private final RefundWorker refunds;
    private final TradeFactIngress ingress;
    private final OrderCancellationService cancellations;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<PaymentGateway> gateways;

    PaymentWorker(PaymentService service, TradeJobQueue queue, PaymentLedger ledger, RefundWorker refunds,
                  TradeFactIngress ingress, OrderCancellationService cancellations, JdbcTemplate jdbc,
                  ObjectProvider<PaymentGateway> gateways) {
        this.service = service;
        this.queue = queue;
        this.ledger = ledger;
        this.refunds = refunds;
        this.ingress = ingress;
        this.cancellations = cancellations;
        this.jdbc = jdbc;
        this.gateways = gateways;
    }

    @Scheduled(initialDelayString = "${pettravel.trade.worker-initial-delay:1000}",
            fixedDelayString = "${pettravel.trade.worker-delay:1000}")
    public void runOnce() {
        PaymentGateway gateway = gateways.getIfAvailable();
        if (gateway != null) {
            requestExpiredClosures();
            for (long id : queue.dueOperations(service.now())) {
                processOperation(id, gateway);
            }
        }
        for (long id : queue.dueFacts(service.now())) {
            processFact(id);
        }
        refunds.enqueueExceptionRefunds();
        refunds.reviewDepartedRefunds();
        if (gateway != null) {
            finishConfirmedClosures();
        }
    }

    private void requestExpiredClosures() {
        List<Long> orderIds = jdbc.queryForList("""
                SELECT o.id FROM appointment_order o
                WHERE o.payment_policy = 'GATEWAY' AND o.order_status = 0 AND o.is_deleted = 0
                  AND o.payment_deadline_at_utc <= ?
                  AND NOT EXISTS (
                      SELECT 1 FROM trade_operation t WHERE t.order_id = o.id AND t.operation_type = 'CLOSE'
                  )
                ORDER BY o.payment_deadline_at_utc, o.id LIMIT ?
                """, Long.class, service.now(), ORDER_BATCH_SIZE);
        for (long id : orderIds) {
            try {
                service.requestClose(id, null, true);
            } catch (RuntimeException failure) {
                log.warn("网关订单超时处理延后，订单号={}", id);
            }
        }
    }

    private void processOperation(long id, PaymentGateway gateway) {
        TradeOperation job = queue.claimOperation(id, service.now());
        if (job == null) {
            return;
        }
        if (TradeJobQueue.REFUND_CREATE.equals(job.getOperationType())) {
            refunds.process(job, gateway);
            return;
        }
        PaymentLedger.Dispatch dispatch = null;
        try {
            dispatch = ledger.prepare(job);
            switch (dispatch.action()) {
                case DONE -> complete(job);
                case CLOSE_CONFIRMED -> complete(job, 0);
                case CAPTURE_HELD -> ledger.terminalOperation(job, job.getRetryCount(), "CLOSE_CAPTURE_REQUIRES_REVIEW");
                case REFUND_PENDING -> retryOperation(job, "CLOSE_AWAITS_REFUND");
                case CLOSE -> {
                    if (job.getRetryCount() >= MAX_RETRIES) {
                        ledger.terminalOperation(job, job.getRetryCount(), "CLOSE_FACT_REVIEW_REQUIRED");
                    } else {
                        execute(job, dispatch, gateway);
                    }
                }
                case CREATE, FIND_OR_CREATE, QUERY -> execute(job, dispatch, gateway);
                case LEASE_LOST -> {
                    // 最新的领取者继续处理。
                }
            }
        } catch (RuntimeException error) {
            // 连接超时、调用后落库异常或应答丢失均无法证明网关没有扣款。
            PaymentAttempt attempt = dispatch == null ? null : dispatch.attempt();
            if (attempt != null && dispatch.action() != PaymentLedger.Action.QUERY) {
                ledger.markUnknown(job, attempt.getId());
            }
            retryOperation(job, "GATEWAY_RESULT_UNCERTAIN");
        }
    }

    private void execute(TradeOperation job, PaymentLedger.Dispatch dispatch, PaymentGateway gateway) {
        PaymentAttempt attempt = dispatch.attempt();
        if (!Objects.equals(attempt.getProviderAccount(), gateway.providerAccount())) {
            throw new PaymentGateway.Unavailable("支付渠道账户不一致");
        }
        PaymentCommand command = new PaymentCommand(attempt.getMerchantPaymentNo(), attempt.getOrderId(),
                attempt.getAmountMinor(), attempt.getCurrency());
        Observation result;
        String source = "COMMAND";
        switch (dispatch.action()) {
            case CREATE -> result = gateway.createPayment(command);
            case QUERY -> {
                result = gateway.queryPayment(command);
                source = "QUERY";
            }
            case CLOSE -> result = gateway.closePayment(command);
            case FIND_OR_CREATE -> {
                result = gateway.queryPayment(command);
                source = "QUERY";
                if ("NOT_FOUND".equals(result.eventStatus())) {
                    ingress.persist(result, source, null);
                    // 查无记录只是当下结果。重发同一个商户号仍需确认关单意图没有胜出。
                    PaymentLedger.Action action = ledger.prepare(job).action();
                    if (action == PaymentLedger.Action.LEASE_LOST) {
                        return;
                    }
                    if (action == PaymentLedger.Action.DONE) {
                        complete(job);
                        return;
                    }
                    result = gateway.createPayment(command);
                    source = "COMMAND";
                }
            }
            default -> throw new IllegalStateException("未识别的网关命令");
        }
        ingress.persist(result, source, null);
        handleResponse(job, dispatch.action(), attempt, result.eventStatus());
    }

    private void handleResponse(TradeOperation job, PaymentLedger.Action action,
                                PaymentAttempt attempt, String status) {
        if ("UNKNOWN".equals(status) || "NOT_FOUND".equals(status)) {
            // 主动查单失败仍保留上次已证实的 OPEN。创建或关单结果丢失才转 UNKNOWN。
            if (action != PaymentLedger.Action.QUERY) {
                ledger.markUnknown(job, attempt.getId());
            }
            retryOperation(job, "GATEWAY_RESULT_UNCERTAIN");
            return;
        }
        if (action == PaymentLedger.Action.CLOSE) {
            if (FINAL_GATEWAY_STATES.contains(status)) {
                // 先消费事实，下一轮按照更新后的账本确认关单。
                schedule(job, job.getRetryCount() + 1, 0, null);
            } else {
                retryOperation(job, "GATEWAY_CLOSE_PENDING");
            }
            return;
        }
        if ("OPEN".equals(status) && action == PaymentLedger.Action.QUERY) {
            schedule(job, 0, POLL_SECONDS, null);
            return;
        }
        if (FINAL_GATEWAY_STATES.contains(status) || "OPEN".equals(status)) {
            complete(job);
        } else {
            retryOperation(job, "GATEWAY_STATUS_UNSUPPORTED");
        }
    }

    private void processFact(long id) {
        TradeFact fact = queue.claimFact(id, service.now());
        if (fact == null) {
            return;
        }
        if (RefundWorker.handles(fact)) {
            refunds.processFact(fact);
            return;
        }
        try {
            ledger.apply(fact);
        } catch (RuntimeException error) {
            int retries = fact.getRetryCount() + 1;
            if (retries >= MAX_RETRIES) {
                ledger.terminalFact(fact, retries, "PAYMENT_FACT_REVIEW_REQUIRED");
                log.warn("网关事实需要复核，事实号={}", fact.getId());
            } else {
                LocalDateTime now = service.now();
                queue.finishFact(fact, TradeFactStatus.PENDING, retries, now.plusSeconds(backoff(retries)), now,
                        "PAYMENT_FACT_RETRY");
            }
        }
    }

    private void finishConfirmedClosures() {
        List<CloseCandidate> orders = jdbc.query("""
                SELECT t.id, t.order_id, t.operation_key, t.retry_count
                FROM trade_operation t INNER JOIN appointment_order o ON o.id = t.order_id
                WHERE t.operation_type = 'CLOSE' AND t.status = 'SUCCEEDED' AND t.next_attempt_at_utc <= ?
                  AND (t.last_error_code IS NULL OR t.last_error_code <> ?)
                  AND o.payment_policy = 'GATEWAY' AND o.order_status = 0 AND o.is_deleted = 0
                ORDER BY t.next_attempt_at_utc, t.id LIMIT ?
                """, (rs, index) -> new CloseCandidate(rs.getLong("id"), rs.getLong("order_id"),
                rs.getString("operation_key"), rs.getInt("retry_count")), service.now(),
                PaymentLedger.CLOSE_LOCAL_REVIEW, ORDER_BATCH_SIZE);
        for (CloseCandidate order : orders) {
            try {
                String reason = order.operationKey().startsWith(CLOSE_TIMEOUT) ? "PAYMENT_TIMEOUT" : "USER_UNPAID";
                if (cancellations.closeGateway(order.orderId(), reason)) {
                    continue;
                }
            } catch (RuntimeException failure) {
                log.warn("已确认的网关关单待恢复，订单号={}", order.orderId());
            }
            int retries = order.retries() + 1;
            boolean manual = retries >= MAX_RETRIES;
            if (ledger.deferConfirmedClose(order.id(), order.orderId(), order.retries(),
                    service.now().plusSeconds(backoff(retries)), manual) && manual) {
                log.warn("已确认的网关关单转人工复核，订单号={}", order.orderId());
            }
        }
    }

    private void retryOperation(TradeOperation job, String code) {
        int retries = job.getRetryCount() + 1;
        if (retries >= MAX_RETRIES) {
            ledger.terminalOperation(job, retries, code);
            log.warn("支付网关结果需要人工复核，命令号={}，原因={}", job.getId(), code);
        } else {
            schedule(job, retries, backoff(retries), code);
        }
    }

    private void schedule(TradeOperation job, int retries, int delay, String code) {
        LocalDateTime now = service.now();
        queue.finishOperation(job, TradeOperationStatus.PENDING, retries, now.plusSeconds(delay), now, code);
    }

    private void complete(TradeOperation job) {
        complete(job, job.getRetryCount());
    }

    private void complete(TradeOperation job, int retries) {
        LocalDateTime now = service.now();
        queue.finishOperation(job, TradeOperationStatus.SUCCEEDED, retries, now, now, null);
    }

    private static int backoff(int attempt) {
        return Math.min(1 << attempt, 120);
    }

    private record CloseCandidate(long id, long orderId, String operationKey, int retries) {
    }
}
