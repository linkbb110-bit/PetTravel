package com.nfu.pettravel.payment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.entity.TradeException;
import com.nfu.pettravel.entity.TradeFact;
import com.nfu.pettravel.entity.TradeOperation;
import com.nfu.pettravel.enums.TradeExceptionStatus;
import com.nfu.pettravel.enums.TradeFactStatus;
import com.nfu.pettravel.enums.TradeOperationStatus;
import com.nfu.pettravel.mapper.TradeExceptionMapper;
import com.nfu.pettravel.payment.RefundLedger.Dispatch;
import com.nfu.pettravel.payment.gateway.PaymentGateway;
import com.nfu.pettravel.payment.gateway.PaymentGateway.Observation;
import com.nfu.pettravel.payment.gateway.PaymentGateway.RefundCommand;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 在短事务间执行外部退款请求。响应不明时沿用原商户退款号主动查单。
 *
 * @author Codex
 * @date 2026/12/14
 */
@Component
@Slf4j
class RefundWorker {
    private static final int MAX_RETRIES = 8;
    private static final int EXCEPTION_BATCH_SIZE = 20;
    private static final int DEPARTURE_REVIEW_BATCH_SIZE = 20;
    private static final int EXCEPTION_RETRY_SECONDS = 15;
    private static final int EXCEPTION_REVIEW_MINUTES = 10;

    private final RefundService refunds;
    private final RefundLedger ledger;
    private final PaymentService clock;
    private final TradeJobQueue queue;
    private final TradeFactIngress ingress;
    private final TradeExceptionMapper exceptions;

    RefundWorker(RefundService refunds, RefundLedger ledger, PaymentService clock, TradeJobQueue queue,
                 TradeFactIngress ingress, TradeExceptionMapper exceptions) {
        this.refunds = refunds;
        this.ledger = ledger;
        this.clock = clock;
        this.queue = queue;
        this.ingress = ingress;
        this.exceptions = exceptions;
    }

    void process(TradeOperation job, PaymentGateway gateway) {
        try {
            execute(job, gateway, ledger.prepare(job, false));
        } catch (RuntimeException failure) {
            // 传输超时和持久化失败都可能发生于真实退款之后。
            ledger.markUnknown(job);
            retry(job, "REFUND_GATEWAY_RESULT_UNKNOWN");
        }
    }

    private void execute(TradeOperation job, PaymentGateway gateway, Dispatch dispatch) {
        switch (dispatch.action()) {
            case DONE -> finishOperation(job);
            case MANUAL -> manual(job, job.getRetryCount(), "REFUND_DISPATCH_REVIEW_REQUIRED");
            case LEASE_LOST -> {
                // 领取代次已经改变，交给新的领取者。
            }
            case SEND, QUERY -> {
                if (job.getRetryCount() >= MAX_RETRIES) {
                    manual(job, job.getRetryCount(), "REFUND_GATEWAY_RESULT_UNKNOWN");
                } else if (!Objects.equals(dispatch.account(), gateway.providerAccount())) {
                    throw new PaymentGateway.Unavailable("退款渠道账户不一致");
                } else if (dispatch.action() == RefundLedger.Action.SEND) {
                    persistResponse(job, gateway.requestRefund(dispatch.command()), "COMMAND");
                } else {
                    query(job, gateway, dispatch);
                }
            }
        }
    }

    private void query(TradeOperation job, PaymentGateway gateway, Dispatch dispatch) {
        Observation result = gateway.queryRefund(dispatch.command());
        if (!notFoundFor(result, dispatch.command(), dispatch.account())) {
            persistResponse(job, result, "QUERY");
            return;
        }
        ingress.persist(result, "QUERY", null);
        // 查无结果只能授权同号重发，并在发送前重新检查订单、证据和租约。
        execute(job, gateway, ledger.prepare(job, true));
    }

    private static boolean notFoundFor(Observation result, RefundCommand request, String account) {
        return "REFUND".equals(result.eventType()) && "NOT_FOUND".equals(result.eventStatus())
                && Objects.equals(result.providerAccount(), account)
                && Objects.equals(result.orderId(), request.orderId())
                && Objects.equals(result.merchantRefundNo(), request.merchantRefundNo())
                && Objects.equals(result.merchantPaymentNo(), request.merchantPaymentNo())
                && Objects.equals(result.currency(), request.currency())
                && Objects.equals(result.amountMinor(), request.amountMinor());
    }

    private void persistResponse(TradeOperation job, Observation result, String source) {
        ingress.persist(result, source, null);
        if ("SUCCEEDED".equals(result.eventStatus()) || "FAILED".equals(result.eventStatus())) {
            // 收件与结算是独立事务。下一轮只在已消费的终态证据生效后结束命令。
            LocalDateTime now = clock.now();
            queue.finishOperation(job, TradeOperationStatus.PENDING, job.getRetryCount() + 1,
                    now.plusSeconds(2), now, null);
            return;
        }
        ledger.markUnknown(job);
        retry(job, "REFUND_GATEWAY_RESULT_UNKNOWN");
    }

    static boolean handles(TradeFact fact) {
        return "REFUND".equals(fact.getEventType()) || fact.getMerchantRefundNo() != null;
    }

    void processFact(TradeFact fact) {
        try {
            ledger.apply(fact);
        } catch (RuntimeException failure) {
            int retries = fact.getRetryCount() + 1;
            if (retries >= MAX_RETRIES) {
                ledger.terminalFact(fact, retries);
                log.warn("退款事实需要人工复核，事实号={}", fact.getId());
            } else {
                LocalDateTime now = clock.now();
                queue.finishFact(fact, TradeFactStatus.PENDING, retries, now.plusSeconds(backoff(retries)), now,
                        "REFUND_FACT_RETRY");
            }
        }
    }

    void reviewDepartedRefunds() {
        for (long refundId : ledger.dueDepartureReviews(DEPARTURE_REVIEW_BATCH_SIZE)) {
            try {
                if (ledger.reviewDepartedRefund(refundId)) {
                    log.warn("退款未结算且已到出发时刻，退款号={}", refundId);
                }
            } catch (RuntimeException failure) {
                log.warn("到期退款复核待重试，退款号={}", refundId);
            }
        }
    }

    void enqueueExceptionRefunds() {
        LocalDateTime now = clock.now();
        List<TradeException> candidates = exceptions.selectList(Wrappers.<TradeException>lambdaQuery()
                .eq(TradeException::getStatus, TradeExceptionStatus.OPEN)
                .in(TradeException::getExceptionType, RefundLedger.AUTO_REFUND_EXCEPTIONS)
                .isNull(TradeException::getRefundId)
                .isNotNull(TradeException::getOrderId)
                .isNotNull(TradeException::getPaymentId)
                .and(due -> due.isNull(TradeException::getNextCheckAtUtc)
                        .or().le(TradeException::getNextCheckAtUtc, now))
                .orderByAsc(TradeException::getNextCheckAtUtc, TradeException::getId)
                .last("LIMIT " + EXCEPTION_BATCH_SIZE));
        for (TradeException issue : candidates) {
            try {
                if (!refunds.requestExceptionRefund(issue.getOrderId(), issue.getPaymentId(),
                        issue.getExceptionType())) {
                    deferException(issue, now, true);
                }
            } catch (RuntimeException failure) {
                boolean overdue = !issue.getCreateTimeUtc().plusMinutes(EXCEPTION_REVIEW_MINUTES).isAfter(now);
                deferException(issue, now, overdue);
            }
        }
    }

    private void deferException(TradeException issue, LocalDateTime now, boolean manual) {
        int updated = exceptions.update(null, Wrappers.<TradeException>lambdaUpdate()
                .eq(TradeException::getId, issue.getId())
                .eq(TradeException::getStatus, TradeExceptionStatus.OPEN)
                .isNull(TradeException::getRefundId)
                .set(TradeException::getStatus, manual ? TradeExceptionStatus.MANUAL_REVIEW : TradeExceptionStatus.OPEN)
                .set(TradeException::getNextCheckAtUtc, manual ? null : now.plusSeconds(EXCEPTION_RETRY_SECONDS))
                .set(TradeException::getUpdateTimeUtc, now));
        if (updated == 1 && manual) {
            log.warn("异常扣款需要人工复核，异常号={}", issue.getId());
        }
    }

    private void retry(TradeOperation job, String code) {
        int retries = job.getRetryCount() + 1;
        if (retries >= MAX_RETRIES) {
            manual(job, retries, code);
            return;
        }
        LocalDateTime now = clock.now();
        queue.finishOperation(job, TradeOperationStatus.PENDING, retries, now.plusSeconds(backoff(retries)), now, code);
    }

    private void finishOperation(TradeOperation job) {
        LocalDateTime now = clock.now();
        queue.finishOperation(job, TradeOperationStatus.SUCCEEDED, job.getRetryCount(), now, now, null);
    }

    private void manual(TradeOperation job, int retries, String code) {
        ledger.terminalOperation(job, retries, code);
        log.warn("退款命令需要人工复核，命令号={}，原因={}", job.getId(), code);
    }

    private static int backoff(int attempt) {
        return Math.min(1 << attempt, 120);
    }
}
