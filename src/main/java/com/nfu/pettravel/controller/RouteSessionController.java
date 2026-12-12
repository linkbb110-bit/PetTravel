package com.nfu.pettravel.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.RouteSession;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.service.RouteSessionAvailability;
import com.nfu.pettravel.service.SessionBookingMode;
import com.nfu.pettravel.service.SessionBookingService;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.constraints.Positive;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 用户查询可售场次与提交预约的入口。
 *
 * @author Codex
 * @date 2026/12/11
 */
@RestController
@RequestMapping("/api")
@Validated
public class RouteSessionController {
    private static final Pattern POSITIVE_ID = Pattern.compile("[1-9][0-9]{0,18}");

    private final RouteSessionAvailability availability;
    private final SessionBookingMode bookingMode;
    private final SessionBookingService bookingService;

    public RouteSessionController(
            RouteSessionAvailability availability, SessionBookingMode bookingMode, SessionBookingService bookingService) {
        this.availability = availability;
        this.bookingMode = bookingMode;
        this.bookingService = bookingService;
    }

    @GetMapping("/route/{routeId}/sessions")
    public ApiResponse<SessionList> list(
            @PathVariable @Positive long routeId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        List<AvailableSession> sessions = availability.findAvailable(routeId, date, null, RouteSessionAvailability.MAX_RESULTS)
                .stream().map(AvailableSession::from).toList();
        return ApiResponse.success(new SessionList(
                bookingMode.allowsSessionBooking(), bookingMode.allowsLegacyBooking(), sessions));
    }

    @PostMapping("/sessions/{sessionId}/book")
    public ApiResponse<BookingReceipt> book(
            @PathVariable @Positive long sessionId, @RequestBody JsonNode body) {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        SessionBookingService.Booked booked = bookingService.book(userId, sessionId, readPetId(body));
        return ApiResponse.success(new BookingReceipt(Long.toString(booked.orderId()), Long.toString(booked.sessionId()),
                booked.amount(), booked.currency(), booked.remainingStock(), booked.orderStatus()));
    }

    private long readPetId(JsonNode body) {
        // 仅接受宠物 ID，避免将客户端金额、余量或其他不可编辑字段误接入预约合同。
        JsonNode petId = body.isObject() && body.size() == 1 ? body.get("petId") : null;
        if (petId != null && petId.isIntegralNumber() && petId.canConvertToLong() && petId.longValue() > 0) {
            return petId.longValue();
        }
        if (petId != null && petId.isTextual() && POSITIVE_ID.matcher(petId.textValue()).matches()) {
            try {
                return Long.parseLong(petId.textValue());
            } catch (NumberFormatException overflow) {
                throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "宠物 ID 超出支持范围");
            }
        }
        throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "请仅提交正整数宠物 ID");
    }

    /** 同时标识新旧预约入口的可用性，供网页切换预约表单。 */
    public record SessionList(boolean bookingEnabled, boolean legacyBookingEnabled, List<AvailableSession> sessions) {
    }

    /** 供列表展示的库存快照，最终名额以下单事务为准。 */
    public record AvailableSession(String sessionId, String routeId, Instant startsAt, Instant endsAt,
                                   Instant bookingDeadlineAt, BigDecimal price, int availableStock) {
        private static AvailableSession from(RouteSession session) {
            return new AvailableSession(session.getId().toString(), session.getRouteId().toString(),
                    session.getStartsAt().toInstant(ZoneOffset.UTC), session.getEndsAt().toInstant(ZoneOffset.UTC),
                    session.getBookingDeadlineAt().toInstant(ZoneOffset.UTC), session.getPrice(), session.getAvailableStock());
        }
    }

    /** 已持久化的场次订单回执，长整型标识用字符串传输。 */
    public record BookingReceipt(String orderId, String sessionId, BigDecimal amount, String currency,
                                 long remainingStock, OrderStatus orderStatus) {
    }
}
