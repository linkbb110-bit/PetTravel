package com.nfu.pettravel.task;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.entity.CampRoute;
import com.nfu.pettravel.entity.InventoryCompensationTask;
import com.nfu.pettravel.entity.RouteSession;
import com.nfu.pettravel.enums.InventoryTaskType;
import com.nfu.pettravel.enums.RouteSessionStatus;
import com.nfu.pettravel.inventory.InventoryGateway;
import com.nfu.pettravel.inventory.SessionInventoryGateway;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.mapper.CampRouteMapper;
import com.nfu.pettravel.mapper.InventoryCompensationTaskMapper;
import com.nfu.pettravel.mapper.RouteSessionMapper;
import com.nfu.pettravel.service.InventoryReconciliationService;
import com.nfu.pettravel.service.SessionBookingMode;
import com.nfu.pettravel.service.SessionInventoryReconciliationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Component
@Slf4j
public class InventoryRecoveryTask {
    private final InventoryCompensationTaskMapper taskMapper;
    private final AppointmentOrderMapper orderMapper;
    private final CampRouteMapper routeMapper;
    private final InventoryGateway inventoryGateway;
    private final InventoryReconciliationService reconciliationService;
    private final RouteSessionMapper sessionMapper;
    private final InventoryGateway sessionInventory;
    private final SessionInventoryReconciliationService sessionReconciliation;
    private final SessionBookingMode bookingMode;
    private final int batchSize;
    private final int maxRetries;
    private final Duration retryBaseDelay;

    public InventoryRecoveryTask(
            InventoryCompensationTaskMapper taskMapper,
            AppointmentOrderMapper orderMapper,
            CampRouteMapper routeMapper,
            InventoryGateway inventoryGateway,
            InventoryReconciliationService reconciliationService,
            RouteSessionMapper sessionMapper,
            SessionInventoryGateway sessionInventory,
            SessionInventoryReconciliationService sessionReconciliation,
            SessionBookingMode bookingMode,
            @Value("${pettravel.inventory.recovery-batch-size:200}") int batchSize,
            @Value("${pettravel.inventory.max-retries:10}") int maxRetries,
            @Value("${pettravel.inventory.retry-base-delay:30s}") Duration retryBaseDelay) {
        this.taskMapper = taskMapper;
        this.orderMapper = orderMapper;
        this.routeMapper = routeMapper;
        this.inventoryGateway = inventoryGateway;
        this.reconciliationService = reconciliationService;
        this.sessionMapper = sessionMapper;
        this.sessionInventory = sessionInventory.gateway();
        this.sessionReconciliation = sessionReconciliation;
        this.bookingMode = bookingMode;
        this.batchSize = batchSize;
        this.maxRetries = maxRetries;
        this.retryBaseDelay = retryBaseDelay;
    }

    @Scheduled(
            fixedDelayString = "${pettravel.inventory.task-retry-delay:10000}",
            initialDelayString = "${pettravel.inventory.recovery-initial-delay:30000}")
    public void retryDurableTasks() {
        taskMapper.requeueStale(LocalDateTime.now().minusMinutes(2));
        List<InventoryCompensationTask> tasks = taskMapper.findDueTasks(LocalDateTime.now(), batchSize);
        for (InventoryCompensationTask task : tasks) {
            if (taskMapper.claim(task.getId()) != 1) {
                continue;
            }
            try {
                execute(task);
                taskMapper.complete(task.getId());
            } catch (RuntimeException failure) {
                int retryCount = task.getRetryCount() == null ? 0 : task.getRetryCount();
                long multiplier = 1L << Math.min(retryCount, 10);
                LocalDateTime next = LocalDateTime.now().plus(retryBaseDelay.multipliedBy(multiplier));
                taskMapper.retry(task.getId(), next, summarize(failure), maxRetries);
                log.warn("Inventory recovery deferred: taskId={}, type={}",
                        task.getId(), task.getTaskType(), failure);
            }
        }
        reconcileEscalatedTasks();
        reconcileEscalatedSessionTasks();
    }

    @Scheduled(
            fixedDelayString = "${pettravel.inventory.pending-scan-delay:30000}",
            initialDelayString = "${pettravel.inventory.recovery-initial-delay:30000}")
    public void recoverExpiredReservations() {
        long now = System.currentTimeMillis();
        for (CampRoute route : inventoryRoutes()) {
            Set<Long> orderIds;
            try {
                orderIds = inventoryGateway.findExpiredReservations(route.getId(), now, batchSize);
            } catch (RuntimeException failure) {
                // 单条历史路线的异常不能阻塞其他路线及场次的库存恢复。
                log.warn("Legacy reservation scan deferred: routeId={}", route.getId(), failure);
                continue;
            }
            for (Long orderId : orderIds) {
                try {
                    AppointmentOrder order = orderMapper.selectById(orderId);
                    if (order == null) {
                        inventoryGateway.compensateReservation(route.getId(), orderId);
                    } else if (order.getSessionId() == null && Objects.equals(order.getRouteId(), route.getId())) {
                        inventoryGateway.confirm(route.getId(), orderId);
                        taskMapper.markSucceeded(orderId, InventoryTaskType.RESERVATION_CONFIRM.getValue());
                    } else {
                        log.warn("Expired reservation scope does not match its order: routeId={}, orderId={}",
                                route.getId(), orderId);
                    }
                } catch (RuntimeException failure) {
                    log.warn("Expired reservation recovery deferred: routeId={}, orderId={}",
                            route.getId(), orderId, failure);
                }
            }
        }
        for (Long sessionId : inventorySessionIds(true)) {
            recoverExpiredSessionReservations(sessionId, now);
        }
    }

    private void recoverExpiredSessionReservations(long sessionId, long now) {
        Set<Long> orderIds;
        try {
            orderIds = sessionInventory.findExpiredReservations(sessionId, now, batchSize);
        } catch (RuntimeException failure) {
            log.warn("Session reservation scan deferred: sessionId={}", sessionId, failure);
            return;
        }
        for (Long orderId : orderIds) {
            try {
                sessionReconciliation.resolveReservation(sessionId, orderId);
            } catch (RuntimeException failure) {
                log.warn("Expired session reservation recovery deferred: sessionId={}, orderId={}",
                        sessionId, orderId, failure);
            }
        }
    }

    @Scheduled(cron = "${pettravel.inventory.reconcile-cron:0 0/10 * * * ?}")
    public void reconcileRedisWithMysql() {
        for (CampRoute route : inventoryRoutes()) {
            try {
                if (bookingMode.allowsLegacyBooking()
                        || orderMapper.countLegacyOpenOrders(route.getId()) > 0
                        || taskMapper.countUnfinishedLegacyTasks(route.getId()) > 0) {
                    reconciliationService.reconcileAndMarkRequested(route.getId());
                }
            } catch (RuntimeException failure) {
                log.warn("Inventory reconciliation deferred: routeId={}", route.getId(), failure);
            }
        }
        for (Long sessionId : inventorySessionIds(false)) {
            try {
                sessionReconciliation.reconcile(sessionId);
            } catch (RuntimeException failure) {
                log.warn("Session inventory reconciliation deferred: sessionId={}", sessionId, failure);
            }
        }
    }

    private void execute(InventoryCompensationTask task) {
        if (task.getSessionId() != null) {
            executeSessionTask(task);
            return;
        }
        switch (task.getTaskType()) {
            case RESERVATION_CONFIRM -> inventoryGateway.confirm(task.getRouteId(), task.getOrderId());
            case BOOKING_ROLLBACK -> inventoryGateway.compensateReservation(task.getRouteId(), task.getOrderId());
            case ORDER_RELEASE -> inventoryGateway.releaseOrder(task.getRouteId(), task.getOrderId(), 1);
            case ROUTE_RECONCILE -> {
                if (!reconciliationService.reconcile(task.getRouteId())) {
                    throw new IllegalStateException("Route inventory is busy");
                }
            }
            case SESSION_RECONCILE -> throw new IllegalStateException("Session inventory task is missing a session");
        }
    }

    private void executeSessionTask(InventoryCompensationTask task) {
        // 释放任务使用绝对库存，同一提交结果被重复消费时不会重复增加名额。
        boolean completed = switch (task.getTaskType()) {
            case RESERVATION_CONFIRM, BOOKING_ROLLBACK ->
                    sessionReconciliation.resolveReservation(task.getSessionId(), task.getOrderId());
            case ORDER_RELEASE, SESSION_RECONCILE -> sessionReconciliation.reconcile(task.getSessionId());
            case ROUTE_RECONCILE -> throw new IllegalStateException("Route reconciliation has a session");
        };
        if (!completed) {
            throw new IllegalStateException("Session inventory is busy");
        }
    }

    private void reconcileEscalatedTasks() {
        List<Long> routeIds = taskMapper.findNeedsReconcileRouteIds(batchSize);
        if (routeIds == null) {
            return;
        }
        for (Long routeId : routeIds) {
            try {
                if (reconciliationService.reconcile(routeId)) {
                    taskMapper.markNeedsReconcileSucceeded(routeId);
                }
            } catch (RuntimeException failure) {
                log.warn("Escalated inventory reconciliation deferred: routeId={}", routeId, failure);
            }
        }
    }

    private void reconcileEscalatedSessionTasks() {
        for (Long sessionId : taskMapper.findNeedsReconcileSessionIds(batchSize)) {
            try {
                sessionReconciliation.reconcileEscalated(sessionId);
            } catch (RuntimeException failure) {
                log.warn("Escalated session inventory reconciliation deferred: sessionId={}", sessionId, failure);
            }
        }
    }

    private List<Long> inventorySessionIds(boolean scanExpiredReservations) {
        var query = Wrappers.<RouteSession>lambdaQuery().select(RouteSession::getId);
        if (scanExpiredReservations) {
            // 停售、取消或容量变动也可能留下早先的预留。先清理预留，持久对账任务才能同步容量。
            query.ne(RouteSession::getStatus, RouteSessionStatus.DRAFT);
        } else {
            // 已停售场次也会调整容量。即使持久任务的完成通知跨实例重叠，周期对账仍能恢复。
            query.eq(RouteSession::getInventoryReady, true)
                    .or().in(RouteSession::getStatus, RouteSessionStatus.PUBLISHED, RouteSessionStatus.SALES_STOPPED);
        }
        return sessionMapper.selectList(query)
                .stream().map(RouteSession::getId).toList();
    }

    private List<CampRoute> inventoryRoutes() {
        return routeMapper.selectList(Wrappers.<CampRoute>lambdaQuery()
                .eq(CampRoute::getIsDeleted, 0));
    }

    private String summarize(Throwable failure) {
        String message = failure.getMessage();
        String value = message == null ? failure.getClass().getSimpleName() : message;
        return value.length() <= 500 ? value : value.substring(0, 500);
    }
}
