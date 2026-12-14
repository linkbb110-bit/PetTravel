package com.nfu.pettravel.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.common.annotation.AdminOnly;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.payment.FreePaymentService.FreeConfirmation;
import com.nfu.pettravel.payment.RefundService.RefundView;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 本人退款和零元确认，以及受动态管理员权限保护的审核操作。
 *
 * @author Codex
 * @date 2026/12/14
 */
@RestController
@Validated
public class TradeRefundController {
    private final RefundService refunds;
    private final FreePaymentService freePayments;

    TradeRefundController(RefundService refunds, FreePaymentService freePayments) {
        this.refunds = refunds;
        this.freePayments = freePayments;
    }

    @PostMapping("/api/orders/{orderId}/free-confirm")
    public ApiResponse<FreeConfirmation> confirmFree(@PathVariable @Positive long orderId) {
        return ApiResponse.success(freePayments.confirm(currentUser(), orderId));
    }

    @PostMapping("/api/orders/{orderId}/refunds")
    public ApiResponse<RefundView> requestRefund(
            @PathVariable @Positive long orderId,
            @RequestHeader(value = "Idempotency-Key", required = false)
            @Pattern(regexp = "[A-Za-z0-9._:-]{8,128}") String idempotencyKey,
            @RequestBody JsonNode body) {
        if (!singleField(body, "reasonCode") || !body.path("reasonCode").isTextual() || idempotencyKey == null) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
        return ApiResponse.success(refunds.request(currentUser(), orderId, idempotencyKey,
                body.path("reasonCode").textValue()));
    }

    @GetMapping("/api/orders/{orderId}/refunds")
    public ApiResponse<List<RefundView>> getRefunds(@PathVariable @Positive long orderId) {
        return ApiResponse.success(refunds.listOwned(currentUser(), orderId));
    }

    @AdminOnly
    @PostMapping("/api/admin/refunds/{merchantRefundNo}/review")
    public ApiResponse<RefundView> review(
            @PathVariable @Pattern(regexp = "[A-Za-z0-9._:-]{1,64}") String merchantRefundNo,
            @RequestBody JsonNode body) {
        if (!singleField(body, "approve") || !body.path("approve").isBoolean()) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
        return ApiResponse.success(refunds.review(currentUser(), merchantRefundNo, body.path("approve").booleanValue()));
    }

    @AdminOnly
    @PostMapping("/api/admin/refunds/{merchantRefundNo}/unfreeze")
    public ApiResponse<RefundView> unfreeze(
            @PathVariable @Pattern(regexp = "[A-Za-z0-9._:-]{1,64}") String merchantRefundNo) {
        return ApiResponse.success(refunds.unfreeze(currentUser(), merchantRefundNo));
    }

    private static boolean singleField(JsonNode body, String field) {
        return body != null && body.isObject() && body.size() == 1 && body.hasNonNull(field);
    }

    private static long currentUser() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return userId;
    }
}
