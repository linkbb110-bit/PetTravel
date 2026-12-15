package com.nfu.pettravel.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.inventory.SessionInventoryGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 编排场次预约的 Redis 预扣、MySQL 提交及预留确认。
 *
 * @author Codex
 * @date 2026/12/11
 */
@Service
@Slf4j
public class SessionBookingService {
    private final SessionInventoryGateway inventory;
    private final SessionBookingTransactionService transactionService;
    private final SessionInventoryReconciliationService reconciliationService;
    private final InventoryTaskService inventoryTaskService;
    private final OrderNotificationService notificationService;
    private final SessionBookingMode bookingMode;

    public SessionBookingService(
            SessionInventoryGateway inventory,
            SessionBookingTransactionService transactionService,
            SessionInventoryReconciliationService reconciliationService,
            InventoryTaskService inventoryTaskService,
            OrderNotificationService notificationService,
            SessionBookingMode bookingMode) {
        this.inventory = inventory;
        this.transactionService = transactionService;
        this.reconciliationService = reconciliationService;
        this.inventoryTaskService = inventoryTaskService;
        this.notificationService = notificationService;
        this.bookingMode = bookingMode;
    }

    /**
     * 预订一个宠物名额。事务代理正常返回后，才确认 Redis 预留并发送新单通知。
     *
     * @param userId 预约人
     * @param sessionId 场次
     * @param petId 出游宠物
     * @return 已提交的订单及提交时的可用库存
     */
    public Booked book(long userId, long sessionId, long petId) {
        return book(userId, sessionId, petId, null);
    }

    /**
     * 使用已被用户确认的报价。预分配订单号来自提案持久层，锁内授权由该持久层重新核实。
     */
    public Booked bookConfirmed(long userId, long sessionId, long petId, ConfirmedOffer confirmed) {
        return book(userId, sessionId, petId, java.util.Objects.requireNonNull(confirmed));
    }

    private Booked book(long userId, long sessionId, long petId, ConfirmedOffer confirmed) {
        if (!bookingMode.allowsSessionBooking()) {
            throw new BusinessException(ErrorCode.ROUTE_UNAVAILABLE, "场次预约暂未开放");
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("场次预约必须在外部事务之外调用");
        }

        long routeId = transactionService.routeForReservation(sessionId);
        if (confirmed != null && routeId != confirmed.routeId()) {
            throw new BusinessException(ErrorCode.ROUTE_UNAVAILABLE);
        }
        long orderId = confirmed == null ? IdWorker.getId() : confirmed.orderId();
        try {
            inventory.gateway().reserve(sessionId, orderId, 1);
        } catch (RuntimeException failure) {
            if (isUncertainReservationFailure(failure)) {
                resolveFailedBooking(orderId, routeId, sessionId, failure);
            }
            throw failure;
        }

        Booked booked;
        try {
            booked = confirmed == null ? transactionService.createBooking(orderId, userId, routeId, sessionId, petId)
                    : transactionService.createConfirmedBooking(userId, routeId, sessionId, petId, confirmed);
        } catch (RuntimeException failure) {
            resolveFailedBooking(orderId, routeId, sessionId, failure);
            throw failure;
        }

        try {
            if (!reconciliationService.resolveReservation(sessionId, orderId)) {
                log.warn("场次预留等待库存恢复，场次 {}，订单 {}", sessionId, orderId);
            }
        } catch (RuntimeException failure) {
            log.warn("场次预留确认延后，场次 {}，订单 {}", sessionId, orderId, failure);
        }
        try {
            notificationService.notifyNewOrder(orderId);
        } catch (RuntimeException failure) {
            log.warn("场次新单通知发送失败，订单 {}", orderId, failure);
        }
        return booked;
    }

    private boolean isUncertainReservationFailure(RuntimeException failure) {
        if (failure instanceof BusinessException rejected) {
            ErrorCode code = rejected.getErrorCode();
            return code != ErrorCode.STOCK_INSUFFICIENT
                    && code != ErrorCode.INVENTORY_NOT_INITIALIZED
                    && code != ErrorCode.INVENTORY_BUSY;
        }
        return true;
    }

    /**
     * 提交异常可能发生在 MySQL 已经提交之后。持有同一场次锁核实订单，再决定确认或补偿。
     * 处理失败时持久化重试任务，Redis 的待处理集合也会保留未结束的预留。
     */
    private void resolveFailedBooking(long orderId, long routeId, long sessionId, RuntimeException failure) {
        try {
            if (reconciliationService.resolveReservation(sessionId, orderId)) {
                return;
            }
        } catch (RuntimeException recoveryFailure) {
            failure.addSuppressed(recoveryFailure);
        }
        try {
            String reason = failure.getMessage();
            if (reason == null || reason.isBlank()) {
                reason = failure.getClass().getSimpleName();
            }
            inventoryTaskService.recordSessionBookingRollback(orderId, routeId, sessionId,
                    reason.substring(0, Math.min(reason.length(), 500)));
        } catch (RuntimeException taskFailure) {
            failure.addSuppressed(taskFailure);
            log.error("场次预留重试任务登记失败，场次 {}，订单 {}", sessionId, orderId, taskFailure);
        }
    }

    public record ConfirmedOffer(long orderId, long routeId, BigDecimal price, Instant startsAt, Instant endsAt,
                                 Runnable authorize) {
    }

    /** 场次预约成功后返回的订单、价格及库存快照。 */
    public record Booked(
            long orderId,
            long sessionId,
            BigDecimal amount,
            String currency,
            long remainingStock,
            OrderStatus orderStatus) {
    }
}
