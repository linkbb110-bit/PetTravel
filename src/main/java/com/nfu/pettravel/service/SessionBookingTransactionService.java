package com.nfu.pettravel.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.entity.CampRoute;
import com.nfu.pettravel.entity.PetInfo;
import com.nfu.pettravel.entity.RouteSession;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.RouteSessionStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.inventory.SessionInventoryGateway;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.mapper.CampRouteMapper;
import com.nfu.pettravel.mapper.PetInfoMapper;
import com.nfu.pettravel.mapper.RouteSessionMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * 在一个 MySQL 事务内校验场次预约、扣减库存并写入订单和确认任务。
 *
 * @author Codex
 * @date 2026/12/11
 */
@Service
public class SessionBookingTransactionService {
    private static final String CURRENCY = "CNY";

    private final PetInfoMapper petMapper;
    private final CampRouteMapper routeMapper;
    private final RouteSessionMapper sessionMapper;
    private final AppointmentOrderMapper orderMapper;
    private final SessionInventoryGateway inventory;
    private final InventoryTaskService inventoryTaskService;
    private final OrderPaymentWindow paymentWindow;
    private final Clock clock;

    public SessionBookingTransactionService(
            PetInfoMapper petMapper,
            CampRouteMapper routeMapper,
            RouteSessionMapper sessionMapper,
            AppointmentOrderMapper orderMapper,
            SessionInventoryGateway inventory,
            InventoryTaskService inventoryTaskService,
            OrderPaymentWindow paymentWindow,
            ObjectProvider<Clock> clocks) {
        this.petMapper = petMapper;
        this.routeMapper = routeMapper;
        this.sessionMapper = sessionMapper;
        this.orderMapper = orderMapper;
        this.inventory = inventory;
        this.inventoryTaskService = inventoryTaskService;
        this.paymentWindow = paymentWindow;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    long routeForReservation(long sessionId) {
        RouteSession session = sessionMapper.selectById(sessionId);
        requireOpenSession(session, utcNow());
        return session.getRouteId();
    }

    /**
     * 依次锁定宠物、路线及场次。宠物写锁串行化同一宠物的预约，已提交读使后续冲突查询
     * 能看到前一个预约的提交结果。路线共享锁保护状态和标题，场次写锁与库存恢复共用。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public SessionBookingService.Booked createBooking(
            long orderId, long userId, long routeId, long sessionId, long petId) {
        return create(orderId, userId, routeId, sessionId, petId, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public SessionBookingService.Booked createConfirmedBooking(long userId, long routeId, long sessionId, long petId,
                                                                SessionBookingService.ConfirmedOffer confirmed) {
        confirmed.authorize().run();
        return create(confirmed.orderId(), userId, routeId, sessionId, petId, confirmed);
    }

    private SessionBookingService.Booked create(long orderId, long userId, long routeId, long sessionId, long petId,
                                                SessionBookingService.ConfirmedOffer confirmed) {
        lockEligiblePet(userId, petId);
        CampRoute route = lockAvailableRoute(routeId);
        RouteSession session = sessionMapper.lockForInventory(sessionId);
        if (session == null || session.getRouteId() != routeId) {
            throw new BusinessException(ErrorCode.ROUTE_UNAVAILABLE);
        }

        if (hasOverlappingBooking(petId, session)) {
            throw new BusinessException(ErrorCode.DUPLICATE_BOOKING, "该宠物已有时段重叠的预约");
        }
        // 预留可能在等待场次行锁期间被恢复任务回收，持锁验证后才能写入订单。
        if (!inventory.isReserved(sessionId, orderId)) {
            throw new BusinessException(ErrorCode.INVENTORY_BUSY);
        }
        OrderPaymentWindow.BookingTime bookingTime = paymentWindow.bookingTime(session.getStartsAt());
        LocalDateTime now = bookingTime.createdAtUtc();
        requireOpenSession(session, now);
        if (confirmed != null) {
            // 持有场次锁后复查报价与授权，避免管理端改价、改期或等待锁跨越提案截止时间。
            confirmed.authorize().run();
            if (confirmed.price().compareTo(session.getPrice()) != 0
                    || !confirmed.startsAt().equals(session.getStartsAt().toInstant(ZoneOffset.UTC))
                    || !confirmed.endsAt().equals(session.getEndsAt().toInstant(ZoneOffset.UTC))) {
                throw new BusinessException(ErrorCode.AI_CONVERSATION_CONFLICT, "场次价格或时间已变更，请重新确认");
            }
        }
        if (sessionMapper.update(null, Wrappers.<RouteSession>lambdaUpdate()
                .eq(RouteSession::getId, sessionId)
                .eq(RouteSession::getRouteId, routeId)
                .eq(RouteSession::getStatus, RouteSessionStatus.PUBLISHED)
                .eq(RouteSession::getInventoryReady, true)
                .gt(RouteSession::getStartsAt, now)
                .gt(RouteSession::getBookingDeadlineAt, now)
                .gt(RouteSession::getAvailableStock, 0)
                .setSql("available_stock = available_stock - 1, version = version + 1")
                .set(RouteSession::getUpdateTime, now)) != 1) {
            throw new BusinessException(ErrorCode.STOCK_INSUFFICIENT);
        }

        insertOrder(orderId, userId, petId, route, session, bookingTime);
        inventoryTaskService.createSessionReservationConfirmTask(orderId, routeId, sessionId);
        return new SessionBookingService.Booked(orderId, sessionId, session.getPrice(), CURRENCY,
                session.getAvailableStock() - 1L, OrderStatus.WAIT_PAY);
    }

    private void lockEligiblePet(long userId, long petId) {
        PetInfo pet = petMapper.selectOne(Wrappers.<PetInfo>lambdaQuery()
                .eq(PetInfo::getId, petId)
                .last("FOR UPDATE"));
        if (pet == null || Integer.valueOf(1).equals(pet.getIsDeleted())) {
            throw new BusinessException(ErrorCode.PET_NOT_FOUND);
        }
        if (!Long.valueOf(userId).equals(pet.getUserId())) {
            throw new BusinessException(ErrorCode.PET_NOT_OWNED);
        }
        if (pet.getVaccineStatus() == null || !pet.getVaccineStatus().isEligible()) {
            throw new BusinessException(ErrorCode.PET_NOT_ELIGIBLE);
        }
    }

    private CampRoute lockAvailableRoute(long routeId) {
        CampRoute route = routeMapper.selectOne(Wrappers.<CampRoute>lambdaQuery()
                .eq(CampRoute::getId, routeId)
                .last("FOR SHARE"));
        if (route == null || Integer.valueOf(1).equals(route.getIsDeleted())) {
            throw new BusinessException(ErrorCode.ROUTE_NOT_FOUND);
        }
        if (!Integer.valueOf(1).equals(route.getStatus())) {
            throw new BusinessException(ErrorCode.ROUTE_UNAVAILABLE);
        }
        return route;
    }

    private void requireOpenSession(RouteSession session, LocalDateTime now) {
        if (session == null || session.getStatus() != RouteSessionStatus.PUBLISHED
                || !now.isBefore(session.getStartsAt()) || !now.isBefore(session.getBookingDeadlineAt())) {
            throw new BusinessException(ErrorCode.ROUTE_UNAVAILABLE);
        }
        if (!Boolean.TRUE.equals(session.getInventoryReady())) {
            throw new BusinessException(ErrorCode.INVENTORY_NOT_INITIALIZED);
        }
    }

    private boolean hasOverlappingBooking(long petId, RouteSession session) {
        return orderMapper.selectOne(Wrappers.<AppointmentOrder>lambdaQuery()
                .select(AppointmentOrder::getId)
                .eq(AppointmentOrder::getPetId, petId)
                .eq(AppointmentOrder::getIsDeleted, 0)
                .in(AppointmentOrder::getOrderStatus, OrderStatus.WAIT_PAY, OrderStatus.PAID, OrderStatus.COMPLETED)
                .isNotNull(AppointmentOrder::getSessionId)
                .lt(AppointmentOrder::getSessionStartsAt, session.getEndsAt())
                .gt(AppointmentOrder::getSessionEndsAt, session.getStartsAt())
                .last("LIMIT 1")) != null;
    }

    private void insertOrder(long orderId, long userId, long petId, CampRoute route,
                             RouteSession session, OrderPaymentWindow.BookingTime bookingTime) {
        // 兼容展示沿用旧创建时钟，固定截止与场次时间使用 UTC。
        AppointmentOrder order = new AppointmentOrder();
        order.setId(orderId);
        order.setUserId(userId);
        order.setPetId(petId);
        order.setRouteId(route.getId());
        order.setSessionId(session.getId());
        order.setOrderAmount(session.getPrice());
        order.setCurrency(CURRENCY);
        order.setSessionStartsAt(session.getStartsAt());
        order.setSessionEndsAt(session.getEndsAt());
        order.setRouteTitleSnapshot(route.getTitle());
        order.setPaymentPolicy(paymentWindow.policyFor(session.getPrice()));
        order.setPaymentDeadlineAtUtc(bookingTime.deadlineAtUtc());
        order.setOrderStatus(OrderStatus.WAIT_PAY);
        order.setCreateTime(bookingTime.legacyCreationTime());
        order.setUpdateTime(bookingTime.legacyCreationTime());
        order.setIsDeleted(0);
        try {
            if (orderMapper.insert(order) != 1) {
                throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            }
        } catch (DuplicateKeyException duplicate) {
            throw new BusinessException(ErrorCode.DUPLICATE_BOOKING, "该宠物已有该场次的预约");
        }
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }
}
