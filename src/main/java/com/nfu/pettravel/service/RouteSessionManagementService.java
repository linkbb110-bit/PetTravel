package com.nfu.pettravel.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.dto.RouteSessionWriteRequest;
import com.nfu.pettravel.entity.CampRoute;
import com.nfu.pettravel.entity.RouteSession;
import com.nfu.pettravel.enums.RouteSessionStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.mapper.AppointmentOrderMapper.SessionOrderCount;
import com.nfu.pettravel.mapper.CampRouteMapper;
import com.nfu.pettravel.mapper.RouteSessionMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 管理场次定义、库存容量和销售状态。
 *
 * @author Codex
 * @date 2026/12/11
 */
@Service
@Slf4j
@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
public class RouteSessionManagementService {
    private static final int ADMIN_PAGE_SIZE = 100;

    private final RouteSessionMapper sessionMapper;
    private final CampRouteMapper routeMapper;
    private final AppointmentOrderMapper orderMapper;
    private final SessionBookingMode bookingMode;
    private final OrderPaymentWindow paymentWindow;
    private final InventoryTaskService inventoryTasks;
    private final SessionInventoryReconciliationService reconciliation;
    private final Clock clock;

    public RouteSessionManagementService(
            RouteSessionMapper sessionMapper,
            CampRouteMapper routeMapper,
            AppointmentOrderMapper orderMapper,
            SessionBookingMode bookingMode,
            OrderPaymentWindow paymentWindow,
            InventoryTaskService inventoryTasks,
            SessionInventoryReconciliationService reconciliation,
            ObjectProvider<Clock> clocks) {
        this.sessionMapper = sessionMapper;
        this.routeMapper = routeMapper;
        this.orderMapper = orderMapper;
        this.bookingMode = bookingMode;
        this.paymentWindow = paymentWindow;
        this.inventoryTasks = inventoryTasks;
        this.reconciliation = reconciliation;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    @Transactional(readOnly = true)
    public List<SessionView> list(long routeId, Long before) {
        requireRoute(routeMapper.selectById(routeId));
        List<RouteSession> sessions = sessionMapper.selectList(Wrappers.<RouteSession>lambdaQuery()
                .eq(RouteSession::getRouteId, routeId)
                .lt(before != null, RouteSession::getId, before)
                .orderByDesc(RouteSession::getId)
                .last("LIMIT " + ADMIN_PAGE_SIZE));
        if (sessions.isEmpty()) {
            return List.of();
        }
        Map<Long, Long> counts = orderMapper.countActiveSessionOrders(
                        sessions.stream().map(RouteSession::getId).toList())
                .stream().collect(Collectors.toMap(SessionOrderCount::sessionId, SessionOrderCount::activeOrders));
        LocalDateTime now = utcNow();
        return sessions.stream().map(session -> view(session, counts.getOrDefault(session.getId(), 0L), now)).toList();
    }

    @Transactional(readOnly = true)
    public SessionView get(long sessionId) {
        RouteSession session = requireSession(sessionMapper.selectById(sessionId));
        return view(session, countActiveOrders(sessionId), utcNow());
    }

    public long create(long routeId, RouteSessionWriteRequest request) {
        lockRoute(routeId);
        LocalDateTime now = utcNow();
        RouteSession session = new RouteSession();
        session.setRouteId(routeId);
        applyDefinition(session, request);
        validateSchedule(session);
        requireFutureDeadline(session, now);
        session.setAvailableStock(session.getTotalStock());
        session.setStatus(RouteSessionStatus.DRAFT);
        session.setInventoryReady(false);
        session.setVersion(0L);
        session.setCreateTime(now);
        session.setUpdateTime(now);
        if (sessionMapper.insert(session) != 1 || session.getId() == null) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
        return session.getId();
    }

    public void update(long sessionId, RouteSessionWriteRequest request) {
        RouteSession session = lockSession(sessionId);
        LocalDateTime now = utcNow();
        RouteSessionStatus status = session.getStatus();
        if (status == RouteSessionStatus.CANCELLED || status == RouteSessionStatus.FINISHED
                || (status != RouteSessionStatus.DRAFT && !now.isBefore(session.getStartsAt()))) {
            throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT, "已出发或终止的场次不可编辑");
        }
        LocalDateTime previousStartsAt = session.getStartsAt();
        LocalDateTime previousEndsAt = session.getEndsAt();
        LocalDateTime previousDeadline = session.getBookingDeadlineAt();
        int previousTotal = session.getTotalStock();
        int occupied = previousTotal - session.getAvailableStock();

        applyDefinition(session, request);
        validateSchedule(session);
        boolean scheduleChanged = !previousStartsAt.equals(session.getStartsAt())
                || !previousEndsAt.equals(session.getEndsAt()) || !previousDeadline.equals(session.getBookingDeadlineAt());
        if (scheduleChanged) {
            requireFutureDeadline(session, now);
            // 场次写锁串行化下单与改期。READ COMMITTED 使该查询可见刚提交的订单。
            if (countActiveOrders(sessionId) > 0) {
                throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT, "场次已有有效订单，不可修改日程");
            }
            if (status != RouteSessionStatus.DRAFT) {
                requirePaymentBuffer(session);
            }
        }
        if (session.getTotalStock() < occupied) {
            throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT, "总库存不能低于已占用名额");
        }
        boolean synchronize = previousTotal != session.getTotalStock() && status != RouteSessionStatus.DRAFT;
        session.setAvailableStock(session.getTotalStock() - occupied);
        if (synchronize) {
            // 库存容量以 MySQL 为准。直到 Redis 同步新容量前，阻止按旧库存下单。
            session.setInventoryReady(false);
        }
        save(session, now);
        if (synchronize) {
            reconcileAfterCommit(session);
        }
    }

    public void publish(long sessionId) {
        if (!bookingMode.allowsSessionBooking()) {
            throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT, "尚未启用场次预约模式");
        }
        // 与预约相同，先取路线共享锁，再取场次排他锁；路线下架无法越过发布校验。
        RouteSession current = requireSession(sessionMapper.selectById(sessionId));
        CampRoute route = lockRoute(current.getRouteId());
        RouteSession session = lockSession(sessionId);
        LocalDateTime now = utcNow();
        if (!Integer.valueOf(1).equals(route.getStatus())) {
            throw new BusinessException(ErrorCode.ROUTE_UNAVAILABLE);
        }
        requireFutureDeadline(session, now);
        requirePaymentBuffer(session);
        transition(session, RouteSessionStatus.PUBLISHED, now);
        session.setInventoryReady(false);
        save(session, now);
        reconcileAfterCommit(session);
    }

    public void stopSales(long sessionId) {
        RouteSession session = lockSession(sessionId);
        LocalDateTime now = utcNow();
        if (!now.isBefore(session.getStartsAt())) {
            throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT, "场次已出发");
        }
        // 停售只关掉预约入口。原有订单仍通过自己的状态机支付、取消及履约。
        transition(session, RouteSessionStatus.SALES_STOPPED, now);
        save(session, now);
    }

    public void cancel(long sessionId) {
        RouteSession session = lockSession(sessionId);
        LocalDateTime now = utcNow();
        if (session.getStatus() != RouteSessionStatus.DRAFT && !now.isBefore(session.getStartsAt())) {
            throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT, "场次已出发");
        }
        if (countActiveOrders(sessionId) > 0) {
            throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT, "场次已有有效订单，只能停售");
        }
        transition(session, RouteSessionStatus.CANCELLED, now);
        save(session, now);
    }

    private CampRoute lockRoute(long routeId) {
        return requireRoute(routeMapper.selectOne(Wrappers.<CampRoute>lambdaQuery()
                .eq(CampRoute::getId, routeId)
                .last("FOR SHARE")));
    }

    private CampRoute requireRoute(CampRoute route) {
        if (route == null || !Integer.valueOf(0).equals(route.getIsDeleted())) {
            throw new BusinessException(ErrorCode.ROUTE_NOT_FOUND);
        }
        return route;
    }

    private RouteSession lockSession(long sessionId) {
        return requireSession(sessionMapper.lockForInventory(sessionId));
    }

    private RouteSession requireSession(RouteSession session) {
        if (session == null) {
            throw new BusinessException(ErrorCode.SESSION_NOT_FOUND);
        }
        return session;
    }

    private long countActiveOrders(long sessionId) {
        List<SessionOrderCount> counts = orderMapper.countActiveSessionOrders(List.of(sessionId));
        return counts.isEmpty() ? 0 : counts.get(0).activeOrders();
    }

    private void applyDefinition(RouteSession session, RouteSessionWriteRequest request) {
        if (request.startsAt() != null) {
            session.setStartsAt(asUtc(request.startsAt()));
        }
        if (request.endsAt() != null) {
            session.setEndsAt(asUtc(request.endsAt()));
        }
        if (request.bookingDeadlineAt() != null) {
            session.setBookingDeadlineAt(asUtc(request.bookingDeadlineAt()));
        }
        if (request.price() != null) {
            session.setPrice(request.price());
        }
        if (request.totalStock() != null) {
            session.setTotalStock(request.totalStock().intValueExact());
        }
    }

    private void validateSchedule(RouteSession session) {
        if (session.getStartsAt() == null || session.getEndsAt() == null || session.getBookingDeadlineAt() == null
                || session.getPrice() == null || session.getTotalStock() == null) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "请填写完整的场次时间、单价和总库存");
        }
        if (!session.getBookingDeadlineAt().isBefore(session.getStartsAt())
                || !session.getStartsAt().isBefore(session.getEndsAt())) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "预约截止、出发和结束时刻应依次递增");
        }
    }

    private void requireFutureDeadline(RouteSession session, LocalDateTime now) {
        if (!now.isBefore(session.getBookingDeadlineAt())) {
            throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT, "场次预约截止时刻已到");
        }
    }

    private void requirePaymentBuffer(RouteSession session) {
        if (session.getBookingDeadlineAt().isAfter(paymentWindow.latestReservationDeadline(session.getStartsAt()))) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "预约截止与出发之间须预留完整支付窗口");
        }
    }

    private void transition(RouteSession session, RouteSessionStatus target, LocalDateTime now) {
        if (!effectiveStatus(session, now).canTransitionTo(target)) {
            throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT);
        }
        session.setStatus(target);
    }

    private void save(RouteSession session, LocalDateTime now) {
        session.setVersion(session.getVersion() + 1);
        session.setUpdateTime(now);
        if (sessionMapper.updateById(session) != 1) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private void reconcileAfterCommit(RouteSession session) {
        long sessionId = session.getId();
        // 任务与场次一同提交。提交后只做一次尝试，Redis 故障时由持久任务继续处理。
        inventoryTasks.requestSessionReconciliation(session.getRouteId(), sessionId);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    reconciliation.reconcile(sessionId);
                } catch (RuntimeException failure) {
                    log.warn("场次容量同步延后，场次 {}", sessionId, failure);
                }
            }
        });
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }

    private LocalDateTime asUtc(OffsetDateTime value) {
        LocalDateTime utc = value.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        if (utc.getNano() != 0 || utc.getYear() < 1000 || utc.getYear() >= 9999) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "请使用秒精度且在支持范围内的场次时间");
        }
        return utc;
    }

    private static RouteSessionStatus effectiveStatus(RouteSession session, LocalDateTime now) {
        RouteSessionStatus status = session.getStatus();
        return !now.isBefore(session.getEndsAt()) && status.canTransitionTo(RouteSessionStatus.FINISHED)
                ? RouteSessionStatus.FINISHED : status;
    }

    private static SessionView view(RouteSession session, long activeOrders, LocalDateTime now) {
        return new SessionView(session.getId().toString(), session.getRouteId().toString(),
                session.getStartsAt().toInstant(ZoneOffset.UTC), session.getEndsAt().toInstant(ZoneOffset.UTC),
                session.getBookingDeadlineAt().toInstant(ZoneOffset.UTC), session.getPrice(), session.getTotalStock(),
                session.getAvailableStock(), effectiveStatus(session, now), session.getInventoryReady(), activeOrders);
    }

    /** 销售状态与库存概况，无个人订单明细。 */
    public record SessionView(String sessionId, String routeId, Instant startsAt, Instant endsAt,
                              Instant bookingDeadlineAt, BigDecimal price, int totalStock, int availableStock,
                              RouteSessionStatus status, boolean inventoryReady, long activeOrders) {
    }
}
