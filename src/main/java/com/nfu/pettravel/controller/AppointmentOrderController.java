package com.nfu.pettravel.controller;

import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.common.annotation.AdminOnly;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.PaymentPolicy;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.service.AppointmentOrderService;
import com.nfu.pettravel.service.OrderCancellationService;
import com.nfu.pettravel.utils.UserContext;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Positive;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static com.nfu.pettravel.service.AppointmentOrderService.OWNED_ORDERS_PAGE_SIZE;

@RestController
@RequestMapping("/api/order")
@Validated
public class AppointmentOrderController {
    private final AppointmentOrderService orderService;
    private final OrderCancellationService cancellationService;

    public AppointmentOrderController(
            AppointmentOrderService orderService,
            OrderCancellationService cancellationService) {
        this.orderService = orderService;
        this.cancellationService = cancellationService;
    }

    @GetMapping("/mine")
    public ApiResponse<OrderPage> mine(@RequestParam(required = false) @Positive Long before) {
        List<AppointmentOrder> orders = orderService.listOwnedOrders(currentUserId(), before);
        List<OwnedOrder> visible = orders.stream().limit(OWNED_ORDERS_PAGE_SIZE).map(OwnedOrder::from).toList();
        String nextBefore = orders.size() > OWNED_ORDERS_PAGE_SIZE
                ? visible.get(OWNED_ORDERS_PAGE_SIZE - 1).id() : null;
        return ApiResponse.success(new OrderPage(visible, nextBefore));
    }

    @GetMapping("/{orderId}")
    public ApiResponse<OwnedOrder> detail(@PathVariable @Positive long orderId) {
        AppointmentOrder order = orderService.lambdaQuery()
                .eq(AppointmentOrder::getId, orderId)
                .eq(AppointmentOrder::getUserId, currentUserId())
                .eq(AppointmentOrder::getIsDeleted, 0)
                .one();
        if (order == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return ApiResponse.success(OwnedOrder.from(order));
    }

    @PostMapping("/{orderId}/pay")
    public ApiResponse<Void> pay(@PathVariable @Positive long orderId) {
        orderService.pay(orderId, currentUserId());
        return ApiResponse.success();
    }

    @PostMapping("/{orderId}/cancel")
    public ApiResponse<Boolean> cancel(@PathVariable @Positive long orderId) {
        return ApiResponse.success(cancellationService.cancel(orderId, currentUserId()));
    }

    @PostMapping("/{orderId}/complete")
    @AdminOnly
    public ApiResponse<Void> complete(@PathVariable @Positive long orderId) {
        orderService.complete(orderId);
        return ApiResponse.success();
    }

    @GetMapping("/export/timeout")
    @AdminOnly
    public void exportTimeoutOrders(HttpServletResponse response) throws IOException {
        orderService.exportTimeoutOrders(response);
    }

    private long currentUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return userId;
    }

    public record OrderPage(List<OwnedOrder> orders, String nextBefore) {}

    public record OwnedOrder(String id, String petId, String routeId, OrderStatus orderStatus, LocalDateTime createTime,
                             String sessionId, Instant sessionStartsAt, Instant sessionEndsAt,
                             BigDecimal orderAmount, String currency, String routeTitleSnapshot,
                             Instant paymentDeadlineAt, PaymentPolicy paymentPolicy) {
        private static OwnedOrder from(AppointmentOrder order) {
            // 历史路线订单没有场次快照，新增字段保留空值，展示不依赖现有路线价格。
            return new OwnedOrder(order.getId().toString(), order.getPetId().toString(),
                    order.getRouteId().toString(), order.getOrderStatus(), order.getCreateTime(),
                    order.getSessionId() == null ? null : order.getSessionId().toString(),
                    toInstant(order.getSessionStartsAt()), toInstant(order.getSessionEndsAt()),
                    order.getOrderAmount(), order.getCurrency(), order.getRouteTitleSnapshot(),
                    toInstant(order.getPaymentDeadlineAtUtc()), order.getPaymentPolicy());
        }

        private static Instant toInstant(LocalDateTime time) {
            return time == null ? null : time.toInstant(ZoneOffset.UTC);
        }
    }
}
