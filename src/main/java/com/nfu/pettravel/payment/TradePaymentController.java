package com.nfu.pettravel.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.payment.PaymentService.PaymentView;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 本人订单的支付发起及结果查询。请求不接收成交金额、订单归属或渠道结果。
 *
 * @author Codex
 * @date 2026/12/13
 */
@RestController
@Validated
@RequestMapping("/api/orders")
public class TradePaymentController {
    private final PaymentService payments;

    public TradePaymentController(PaymentService payments) {
        this.payments = payments;
    }

    /** 前端能力提示。管理员权限来自本次请求已验证的当前角色。 */
    @GetMapping("/capabilities")
    public ApiResponse<TradeCapabilities> capabilities() {
        currentUser();
        return ApiResponse.success(new TradeCapabilities(payments.demoPaymentsEnabled(), UserContext.getRole() == UserRole.ADMIN));
    }

    @PostMapping("/{orderId}/payments")
    public ApiResponse<PaymentView> start(
            @PathVariable @Positive long orderId,
            @RequestHeader(value = "Idempotency-Key", required = false)
            @Pattern(regexp = "[A-Za-z0-9._:-]{8,128}") String idempotencyKey,
            @RequestBody(required = false) JsonNode input) {
        if (idempotencyKey == null || !supportedChannel(input)) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
        return ApiResponse.success(payments.begin(currentUser(), orderId, idempotencyKey));
    }

    @GetMapping("/{orderId}/payments")
    public ApiResponse<List<PaymentView>> list(@PathVariable @Positive long orderId) {
        return ApiResponse.success(payments.listOwned(currentUser(), orderId));
    }

    @GetMapping("/{orderId}/payments/{merchantPaymentNo}")
    public ApiResponse<PaymentView> get(
            @PathVariable @Positive long orderId,
            @PathVariable @Pattern(regexp = "[A-Za-z0-9._:-]{1,64}") String merchantPaymentNo) {
        return ApiResponse.success(payments.status(currentUser(), orderId, merchantPaymentNo));
    }

    public record TradeCapabilities(boolean demoPaymentsEnabled, boolean transactionAdmin) {
    }

    private static boolean supportedChannel(JsonNode input) {
        if (input == null) {
            return true;
        }
        if (!input.isObject()) {
            return false;
        }
        if (input.isEmpty()) {
            return true;
        }
        JsonNode channel = input.path("channel");
        return input.size() == 1 && channel.isTextual() && "SIMULATOR".equals(channel.textValue());
    }

    private static long currentUser() {
        Long user = UserContext.getUserId();
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return user;
    }
}
