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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Objects;

@Service
public class OrderCancellationTransactionService {
    private final AppointmentOrderMapper orderMapper;
    private final CampRouteMapper routeMapper;
    private final RouteSessionMapper sessionMapper;
    private final InventoryTaskService inventoryTaskService;

    public OrderCancellationTransactionService(
            AppointmentOrderMapper orderMapper,
            CampRouteMapper routeMapper,
            RouteSessionMapper sessionMapper,
            InventoryTaskService inventoryTaskService) {
        this.orderMapper = orderMapper;
        this.routeMapper = routeMapper;
        this.sessionMapper = sessionMapper;
        this.inventoryTaskService = inventoryTaskService;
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

    private CancelledOrder cancel(long orderId, Long expectedUserId, LocalDateTime expiredCutoff,
                                  LocalDateTime decisionUtc) {
        AppointmentOrder order = orderMapper.selectById(orderId);
        if (order == null || Integer.valueOf(1).equals(order.getIsDeleted())) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        Long sessionId = order.getSessionId();
        if (sessionId != null) {
            // 与场次预约和预扣恢复采用同一顺序，先锁场次再更新订单。
            RouteSession session = sessionMapper.lockForInventory(sessionId);
            if (session == null || !Objects.equals(session.getRouteId(), order.getRouteId())) {
                throw new BusinessException(ErrorCode.INVENTORY_OPERATION_FAILED);
            }
        }
        int changed;
        if (decisionUtc != null) {
            changed = orderMapper.closeExpiredFixed(orderId, decisionUtc);
        } else if (expiredCutoff != null) {
            changed = orderMapper.closeExpiredWaitPay(orderId, expiredCutoff);
        } else {
            changed = orderMapper.cancelWaitPay(orderId, expectedUserId);
        }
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
