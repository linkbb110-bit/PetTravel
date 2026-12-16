package com.nfu.pettravel.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.entity.RouteSession;
import com.nfu.pettravel.enums.InventoryTaskType;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.inventory.InventoryGateway;
import com.nfu.pettravel.inventory.SessionInventoryGateway;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.mapper.InventoryCompensationTaskMapper;
import com.nfu.pettravel.mapper.RouteSessionMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;

/**
 * 用已提交的场次库存恢复 Redis，并判定预扣对应的订单事务是否成功。
 */
@Service
@Slf4j
public class SessionInventoryReconciliationService {
    private final SessionInventoryGateway sessionInventory;
    private final InventoryGateway gateway;
    private final RouteSessionMapper sessionMapper;
    private final AppointmentOrderMapper orderMapper;
    private final InventoryCompensationTaskMapper taskMapper;

    public SessionInventoryReconciliationService(SessionInventoryGateway sessionInventory,
                                                 RouteSessionMapper sessionMapper,
                                                 AppointmentOrderMapper orderMapper,
                                                 InventoryCompensationTaskMapper taskMapper) {
        this.sessionInventory = sessionInventory;
        this.gateway = sessionInventory.gateway();
        this.sessionMapper = sessionMapper;
        this.orderMapper = orderMapper;
        this.taskMapper = taskMapper;
    }

    /**
     * 获取 Redis 令牌及 MySQL 场次行锁后写入绝对库存。仍有预扣时保留现有库存供后续重试。
     *
     * @return 成功同步库存且提交了准备状态时为 true
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED,
            rollbackFor = Exception.class)
    public boolean reconcile(long sessionId) {
        return reconcileLocked(sessionId);
    }

    /**
     * 库存重新同步后结束已耗尽常规重试次数的场次任务。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED,
            rollbackFor = Exception.class)
    public boolean reconcileEscalated(long sessionId) {
        boolean reconciled = reconcileLocked(sessionId);
        if (reconciled) {
            taskMapper.markSessionNeedsReconcileSucceeded(sessionId);
        }
        return reconciled;
    }

    private boolean reconcileLocked(long sessionId) {
        String token = acquireUntilCompletion(sessionId);
        if (token == null) {
            return false;
        }
        RouteSession session = sessionMapper.lockForInventory(sessionId);
        return session != null && synchronizeStock(session, token);
    }

    /**
     * 在独立事务内确定提交结果。只有场次相符的订单可以确认预扣，未提交订单回补自己的预扣。
     *
     * @return Redis 已处理预扣或根据 MySQL 库存完成恢复时为 true
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED,
            rollbackFor = Exception.class)
    public boolean resolveReservation(long sessionId, long orderId) {
        RouteSession session = sessionMapper.lockForInventory(sessionId);
        if (session == null) {
            return false;
        }
        AppointmentOrder order = orderMapper.selectOne(Wrappers.<AppointmentOrder>lambdaQuery()
                .eq(AppointmentOrder::getId, orderId)
                .last("FOR UPDATE"));
        if (order != null && (!Objects.equals(order.getSessionId(), sessionId)
                || !Objects.equals(order.getRouteId(), session.getRouteId()))) {
            throw new BusinessException(ErrorCode.INVENTORY_OPERATION_FAILED);
        }

        if (!sessionInventory.resolvePending(sessionId, orderId, order != null)) {
            // 尝试取锁而不等待，避免与先取得 Redis 令牌的对账任务互相等待。
            String token = acquireUntilCompletion(sessionId);
            if (token == null || !synchronizeStock(session, token)) {
                return false;
            }
        }
        if (order != null) {
            taskMapper.markSessionTaskSucceeded(orderId, sessionId, InventoryTaskType.RESERVATION_CONFIRM.getValue());
        }
        return true;
    }

    private boolean synchronizeStock(RouteSession session, String token) {
        if (!gateway.synchronizeStockUnderLock(session.getId(), token, session.getAvailableStock())) {
            return false;
        }
        if (!Boolean.TRUE.equals(session.getInventoryReady())) {
            sessionMapper.markInventoryReady(session.getId());
        }
        return true;
    }

    private String acquireUntilCompletion(long sessionId) {
        String token = gateway.tryAcquireReconciliationLock(sessionId);
        if (token != null) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    try {
                        gateway.releaseReconciliationLock(sessionId, token);
                    } catch (RuntimeException failure) {
                        log.warn("Session inventory lock release deferred to TTL: sessionId={}", sessionId, failure);
                    }
                }
            });
        }
        return token;
    }
}
