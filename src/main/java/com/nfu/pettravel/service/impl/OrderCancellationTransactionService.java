package com.nfu.pettravel.service.impl;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.entity.RouteSession;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.mapper.CampRouteMapper;
import com.nfu.pettravel.mapper.RouteSessionMapper;
import com.nfu.pettravel.service.CancelledOrder;
import com.nfu.pettravel.service.InventoryTaskService;
import com.nfu.pettravel.service.OrderPaymentWindow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Objects;

@Service
public class OrderCancellationTransactionService {
    private final AppointmentOrderMapper orderMapper;
    private final CampRouteMapper routeMapper;
    private final RouteSessionMapper sessionMapper;
    private final InventoryTaskService inventoryTaskService;
    private final OrderPaymentWindow clock;

    public OrderCancellationTransactionService(
            AppointmentOrderMapper orderMapper,
            CampRouteMapper routeMapper,
            RouteSessionMapper sessionMapper,
            InventoryTaskService inventoryTaskService,
            OrderPaymentWindow clock) {
        this.orderMapper = orderMapper;
        this.routeMapper = routeMapper;
        this.sessionMapper = sessionMapper;
        this.inventoryTaskService = inventoryTaskService;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public CancelledOrder cancelWaitPay(long orderId, Long expectedUserId) {
        return cancel(orderId, expectedUserId, null, null);
    }

    /**
     * 关闭已到截止的待付订单，并在同一事务回补 MySQL 库存、登记 Redis 释放任务。
     *
     * @param orderId 订单编号
     * @param expiredCutoff 已到期订单的创建时间上界
     * @return 本次关单的结果
     */
    @Transactional(rollbackFor = Exception.class)
    public CancelledOrder closeExpiredWaitPay(long orderId, LocalDateTime expiredCutoff) {
        return cancel(orderId, null, Objects.requireNonNull(expiredCutoff), null);
    }

    @Transactional(rollbackFor = Exception.class)
    public CancelledOrder closeExpiredFixed(long orderId, LocalDateTime decisionUtc) {
        return cancel(orderId, null, null, Objects.requireNonNull(decisionUtc));
    }

    /**
     * 网关调用及证据落库已完成。事务内重新判定可关单，再按预订归属恢复名额。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public CancelledOrder closeGateway(long orderId, String reason) {
        String operationKey = switch (reason) {
            case "PAYMENT_TIMEOUT" -> "CLOSE_TIMEOUT:" + orderId;
            case "USER_UNPAID" -> "CLOSE_USER:" + orderId;
            default -> throw new IllegalArgumentException("无效的网关关单原因");
        };
        AppointmentOrder order = requireOrder(orderId);
        lockSessionInventory(order);
        int changed = orderMapper.closeGatewayIfConfirmed(orderId, reason, operationKey);
        return releaseStock(order, changed);
    }

    /** 需要结算并恢复库存的交易先锁定场次，再进入订单及退款的锁范围。 */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void lockTradeInventory(long orderId) {
        lockSessionInventory(requireOrder(orderId));
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public CancelledOrder closeAfterRefund(long orderId, long refundId) {
        AppointmentOrder order = requireOrder(orderId);
        // 收件结算已经按场次 → 订单的顺序持有锁。退款流水与库存恢复必须一起提交。
        return releaseStock(order, orderMapper.closeAfterRefund(orderId, refundId, clock.sample().utcSecond()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public CancelledOrder cancelPaidFree(long orderId, long userId) {
        AppointmentOrder order = requireOrder(orderId);
        lockSessionInventory(order);
        if (orderMapper.lockOwnedOrder(orderId, userId) == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        int changed = orderMapper.cancelPaidFree(orderId, userId, clock.sample().utcSecond());
        return releaseStock(order, changed);
    }

    private CancelledOrder cancel(long orderId, Long expectedUserId, LocalDateTime expiredCutoff,
                                  LocalDateTime decisionUtc) {
        AppointmentOrder order = requireOrder(orderId);
        lockSessionInventory(order);
        int changed;
        if (decisionUtc != null) {
            changed = orderMapper.closeExpiredFixed(orderId, decisionUtc);
        } else if (expiredCutoff != null) {
            changed = orderMapper.closeExpiredWaitPay(orderId, expiredCutoff);
        } else {
            changed = orderMapper.cancelWaitPay(orderId, expectedUserId);
        }
        return releaseStock(order, changed);
    }

    private AppointmentOrder requireOrder(long orderId) {
        AppointmentOrder order = orderMapper.selectById(orderId);
        if (order == null || Integer.valueOf(1).equals(order.getIsDeleted())) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return order;
    }

    private void lockSessionInventory(AppointmentOrder order) {
        Long sessionId = order.getSessionId();
        if (sessionId != null) {
            // 与预约和预扣恢复的顺序一致，先持有场次锁，再争抢订单转换。
            RouteSession session = sessionMapper.lockForInventory(sessionId);
            if (session == null || !Objects.equals(session.getRouteId(), order.getRouteId())) {
                throw new BusinessException(ErrorCode.INVENTORY_OPERATION_FAILED);
            }
        }
    }

    private CancelledOrder releaseStock(AppointmentOrder order, int changed) {
        long orderId = order.getId();
        Long sessionId = order.getSessionId();
        if (changed != 1) {
            return CancelledOrder.alreadyHandled(orderId, order.getRouteId(), sessionId);
        }

        if (sessionId == null) {
            if (routeMapper.increaseStock(order.getRouteId(), 1) != 1) {
                throw new BusinessException(ErrorCode.INVENTORY_OPERATION_FAILED);
            }
            inventoryTaskService.createOrderReleaseTask(orderId, order.getRouteId());
        } else {
            if (sessionMapper.restoreStock(sessionId, order.getRouteId()) != 1) {
                throw new BusinessException(ErrorCode.INVENTORY_OPERATION_FAILED);
            }
            inventoryTaskService.createSessionOrderReleaseTask(orderId, order.getRouteId(), sessionId);
        }
        return CancelledOrder.cancelled(orderId, order.getRouteId(), sessionId);
    }
}
