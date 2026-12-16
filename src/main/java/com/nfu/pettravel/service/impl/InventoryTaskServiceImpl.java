package com.nfu.pettravel.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nfu.pettravel.entity.InventoryCompensationTask;
import com.nfu.pettravel.enums.InventoryTaskStatus;
import com.nfu.pettravel.enums.InventoryTaskType;
import com.nfu.pettravel.mapper.InventoryCompensationTaskMapper;
import com.nfu.pettravel.service.InventoryTaskService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

@Service
public class InventoryTaskServiceImpl implements InventoryTaskService {
    private final InventoryCompensationTaskMapper taskMapper;

    public InventoryTaskServiceImpl(InventoryCompensationTaskMapper taskMapper) {
        this.taskMapper = taskMapper;
    }

    @Override
    public void createReservationConfirmTask(long orderId, long routeId) {
        insertTask(orderId, routeId, null, InventoryTaskType.RESERVATION_CONFIRM, null);
    }

    @Override
    public void markReservationConfirmed(long orderId) {
        taskMapper.markSucceeded(orderId, InventoryTaskType.RESERVATION_CONFIRM.getValue());
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordBookingRollback(long orderId, long routeId, String reason) {
        insertTask(orderId, routeId, null, InventoryTaskType.BOOKING_ROLLBACK, reason);
    }

    @Override
    public void createOrderReleaseTask(long orderId, long routeId) {
        insertTask(orderId, routeId, null, InventoryTaskType.ORDER_RELEASE, null);
    }

    @Override
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public boolean hasCommittedOrderReleaseTask(long orderId) {
        return taskMapper.exists(new LambdaQueryWrapper<InventoryCompensationTask>()
                .eq(InventoryCompensationTask::getOrderId, orderId)
                .eq(InventoryCompensationTask::getTaskType, InventoryTaskType.ORDER_RELEASE));
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markOrderReleased(long orderId) {
        // afterCommit 回调仍可能绑定旧连接，释放完成记录需要新的提交边界。
        taskMapper.markSucceeded(orderId, InventoryTaskType.ORDER_RELEASE.getValue());
    }

    @Override
    public void requestRouteReconciliation(long routeId) {
        LocalDateTime now = LocalDateTime.now();
        if (taskMapper.resetRouteReconciliation(routeId, now) == 1) {
            return;
        }
        try {
            insertTask(routeId, routeId, null, InventoryTaskType.ROUTE_RECONCILE, null);
        } catch (DuplicateKeyException concurrentInsert) {
            taskMapper.resetRouteReconciliation(routeId, now);
        }
    }

    @Override
    public void createSessionReservationConfirmTask(long orderId, long routeId, long sessionId) {
        insertTask(orderId, routeId, sessionId, InventoryTaskType.RESERVATION_CONFIRM, null);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordSessionBookingRollback(long orderId, long routeId, long sessionId, String reason) {
        insertTask(orderId, routeId, sessionId, InventoryTaskType.BOOKING_ROLLBACK, reason);
    }

    @Override
    public void createSessionOrderReleaseTask(long orderId, long routeId, long sessionId) {
        insertTask(orderId, routeId, sessionId, InventoryTaskType.ORDER_RELEASE, null);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markSessionOrderReleased(long orderId, long sessionId) {
        taskMapper.markSessionTaskSucceeded(orderId, sessionId, InventoryTaskType.ORDER_RELEASE.getValue());
    }

    @Override
    public void requestSessionReconciliation(long routeId, long sessionId) {
        // DATETIME 按秒保存。取整避免 MySQL 向上舍入并推迟应立即可领取的任务。
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        if (taskMapper.resetSessionReconciliation(sessionId, now) == 0
                && !insertTask(sessionId, routeId, sessionId, InventoryTaskType.SESSION_RECONCILE, null, now)) {
            taskMapper.resetSessionReconciliation(sessionId, now);
        }
    }

    private boolean insertTask(long orderId, long routeId, Long sessionId, InventoryTaskType taskType, String reason) {
        return insertTask(orderId, routeId, sessionId, taskType, reason, LocalDateTime.now());
    }

    private boolean insertTask(long orderId, long routeId, Long sessionId, InventoryTaskType taskType,
                               String reason, LocalDateTime now) {
        InventoryCompensationTask existing = taskMapper.selectOne(
                new LambdaQueryWrapper<InventoryCompensationTask>()
                        .eq(InventoryCompensationTask::getOrderId, orderId)
                        .eq(InventoryCompensationTask::getTaskType, taskType));
        if (existing != null) {
            return false;
        }
        InventoryCompensationTask task = new InventoryCompensationTask();
        task.setOrderId(orderId);
        task.setRouteId(routeId);
        task.setSessionId(sessionId);
        task.setTaskType(taskType);
        task.setTaskStatus(InventoryTaskStatus.PENDING);
        task.setRetryCount(0);
        task.setNextRetryTime(now);
        task.setLastError(reason);
        task.setCreateTime(now);
        task.setUpdateTime(now);
        try {
            return taskMapper.insert(task) == 1;
        } catch (DuplicateKeyException ignored) {
            // The unique (order_id, task_type) key makes concurrent inserts idempotent.
            return false;
        }
    }
}
