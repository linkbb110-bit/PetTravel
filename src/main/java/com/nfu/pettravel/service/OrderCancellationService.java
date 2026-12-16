package com.nfu.pettravel.service;

import com.nfu.pettravel.cache.RouteCacheService;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.PaymentPolicy;
import com.nfu.pettravel.inventory.InventoryGateway;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.payment.PaymentService;
import com.nfu.pettravel.service.impl.OrderCancellationTransactionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@Slf4j
public class OrderCancellationService {
    private final OrderCancellationTransactionService transactionService;
    private final InventoryGateway inventoryGateway;
    private final InventoryTaskService inventoryTaskService;
    private final SessionInventoryReconciliationService sessionReconciliation;
    private final RouteCacheService routeCacheService;
    private final AppointmentOrderMapper orderMapper;
    private final PaymentService paymentService;

    public OrderCancellationService(
            OrderCancellationTransactionService transactionService,
            InventoryGateway inventoryGateway,
            InventoryTaskService inventoryTaskService,
            SessionInventoryReconciliationService sessionReconciliation,
            RouteCacheService routeCacheService,
            AppointmentOrderMapper orderMapper,
            PaymentService paymentService) {
        this.transactionService = transactionService;
        this.inventoryGateway = inventoryGateway;
        this.inventoryTaskService = inventoryTaskService;
        this.sessionReconciliation = sessionReconciliation;
        this.routeCacheService = routeCacheService;
        this.orderMapper = orderMapper;
        this.paymentService = paymentService;
    }

    public boolean cancel(long orderId, Long expectedUserId) {
        AppointmentOrder order = orderMapper.selectById(orderId);
        if (order != null && order.getPaymentPolicy() == PaymentPolicy.GATEWAY) {
            // 保持旧接口布尔值表示已完成关单。提交关单意图期间不能告知用户已释放。
            paymentService.requestClose(orderId, expectedUserId, false);
            return false;
        }
        if (order != null && expectedUserId != null && order.getPaymentPolicy() == PaymentPolicy.FREE
                && order.getOrderStatus() == OrderStatus.PAID) {
            return releaseAfterCommit(transactionService.cancelPaidFree(orderId, expectedUserId));
        }
        return releaseAfterCommit(transactionService.cancelWaitPay(orderId, expectedUserId));
    }

    public void lockTradeInventory(long orderId) {
        transactionService.lockTradeInventory(orderId);
    }

    public boolean closeAfterRefund(long orderId, long refundId) {
        return releaseAfterCommit(transactionService.closeAfterRefund(orderId, refundId));
    }

    public boolean closeGateway(long orderId, String reason) {
        return releaseAfterCommit(transactionService.closeGateway(orderId, reason));
    }

    /**
     * 使用扫描的截止快照关闭待支付订单。只有实际发生关单时才安排库存释放。
     *
     * @param orderId 订单编号
     * @param expiredCutoff 已到期订单的创建时间上界
     * @return 本次赢得订单状态更新时为 true
     */
    public boolean closeExpired(long orderId, LocalDateTime expiredCutoff) {
        return releaseAfterCommit(transactionService.closeExpiredWaitPay(orderId, expiredCutoff));
    }

    /** 使用固定截止重新判定逾期，只由成功关单的事务登记一笔库存释放。 */
    public boolean closeExpiredFixed(long orderId, LocalDateTime decisionUtc) {
        return releaseAfterCommit(transactionService.closeExpiredFixed(orderId, decisionUtc));
    }

    private boolean releaseAfterCommit(CancelledOrder result) {
        if (!result.cancelled()) {
            return false;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // 取消可能加入外层事务，直到外层提交才对 Redis 执行不可回滚的释放。
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    releaseIfCommitted(result);
                }
            });
        } else {
            release(result);
        }
        return true;
    }

    private void releaseIfCommitted(CancelledOrder result) {
        try {
            // 外层事务可提交，但取消操作可能已随保存点回滚。
            if (inventoryTaskService.hasCommittedOrderReleaseTask(result.orderId())) {
                release(result);
            }
        } catch (RuntimeException lookupFailure) {
            log.warn("Redis order release deferred after commit: orderId={}", result.orderId(), lookupFailure);
        }
    }

    private void release(CancelledOrder result) {
        routeCacheService.evict();
        try {
            if (result.sessionId() == null) {
                inventoryGateway.releaseOrder(result.routeId(), result.orderId(), 1);
                inventoryTaskService.markOrderReleased(result.orderId());
            } else if (sessionReconciliation.reconcile(result.sessionId())) {
                inventoryTaskService.markSessionOrderReleased(result.orderId(), result.sessionId());
            }
        } catch (RuntimeException releaseFailure) {
            // MySQL task was committed together with cancellation; scheduled recovery will retry Redis.
            log.warn("Redis order release deferred: orderId={}, cause={}",
                    result.orderId(), releaseFailure.toString());
        }
    }
}
