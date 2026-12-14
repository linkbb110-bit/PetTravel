package com.nfu.pettravel.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.common.annotation.AdminOnly;
import com.nfu.pettravel.enums.PaymentAttemptStatus;
import com.nfu.pettravel.enums.RefundOrderStatus;
import com.nfu.pettravel.enums.TradeExceptionStatus;
import com.nfu.pettravel.enums.TradeOperationStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.payment.TradeAdminService.ExceptionItem;
import com.nfu.pettravel.payment.TradeAdminService.OperationItem;
import com.nfu.pettravel.payment.TradeAdminService.Page;
import com.nfu.pettravel.payment.TradeAdminService.PaymentItem;
import com.nfu.pettravel.payment.TradeAdminService.RefundItem;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.constraints.Positive;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 交易运营入口，使用请求时的管理员权限控制账本查询和安全重试。
 *
 * @author Codex
 * @date 2026/12/14
 */
@RestController
@RequestMapping("/api/admin")
@AdminOnly
@Validated
public class TradeAdminController {
    private final TradeAdminService trades;

    TradeAdminController(TradeAdminService trades) {
        this.trades = trades;
    }

    @GetMapping("/payments")
    public ApiResponse<Page<PaymentItem>> payments(
            @RequestParam(required = false) @Positive Long before,
            @RequestParam(required = false) @Positive Long orderId,
            @RequestParam(required = false) PaymentAttemptStatus status) {
        return ApiResponse.success(trades.payments(before, orderId, status));
    }

    @GetMapping("/refunds")
    public ApiResponse<Page<RefundItem>> refunds(
            @RequestParam(required = false) @Positive Long before,
            @RequestParam(required = false) @Positive Long orderId,
            @RequestParam(required = false) RefundOrderStatus status) {
        return ApiResponse.success(trades.refunds(before, orderId, status));
    }

    @GetMapping("/trade-exceptions")
    public ApiResponse<Page<ExceptionItem>> exceptions(
            @RequestParam(required = false) @Positive Long before,
            @RequestParam(required = false) @Positive Long orderId,
            @RequestParam(required = false) TradeExceptionStatus status) {
        return ApiResponse.success(trades.exceptions(before, orderId, status));
    }

    @GetMapping("/trade-operations")
    public ApiResponse<Page<OperationItem>> operations(
            @RequestParam(required = false) @Positive Long before,
            @RequestParam(required = false) @Positive Long orderId,
            @RequestParam(required = false) TradeOperationStatus status) {
        return ApiResponse.success(trades.operations(before, orderId, status));
    }

    @PostMapping("/trade-operations/{operationId}/retry")
    public ApiResponse<Void> retryOperation(@PathVariable @Positive long operationId,
                                            @RequestBody(required = false) JsonNode body) {
        trades.retryOperation(actor(body), operationId);
        return ApiResponse.success();
    }

    @PostMapping("/trade-facts/{factId}/retry")
    public ApiResponse<Void> retryFact(@PathVariable @Positive long factId,
                                       @RequestBody(required = false) JsonNode body) {
        trades.retryFact(actor(body), factId);
        return ApiResponse.success();
    }

    private static long actor(JsonNode body) {
        if (body != null) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "重试请求不接收交易数据");
        }
        Long actorId = UserContext.getUserId();
        if (actorId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return actorId;
    }
}
