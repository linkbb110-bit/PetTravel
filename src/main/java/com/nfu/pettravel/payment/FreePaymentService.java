package com.nfu.pettravel.payment;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.entity.PaymentAttempt;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.PaymentAttemptStatus;
import com.nfu.pettravel.enums.PaymentPolicy;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.mapper.PaymentAttemptMapper;
import com.nfu.pettravel.service.OrderPaymentWindow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

/**
 * 零元订单使用本地账本和订单行锁。零元确认不产生任何渠道请求。
 *
 * @author Codex
 * @date 2026/12/14
 */
@Service
public class FreePaymentService {
    private final AppointmentOrderMapper orders;
    private final PaymentAttemptMapper attempts;
    private final OrderPaymentWindow clock;

    FreePaymentService(AppointmentOrderMapper orders, PaymentAttemptMapper attempts, OrderPaymentWindow clock) {
        this.orders = orders;
        this.attempts = attempts;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public FreeConfirmation confirm(long userId, long orderId) {
        AppointmentOrder order = orders.lockOwnedOrder(orderId, userId);
        if (order == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (order.getPaymentPolicy() != PaymentPolicy.FREE) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
        String merchantNo = "FREE-" + orderId;
        if ((order.getOrderStatus() == OrderStatus.PAID || order.getOrderStatus() == OrderStatus.COMPLETED)
                && order.getAppliedPaymentId() != null) {
            return new FreeConfirmation(Long.toString(orderId), merchantNo, PaymentAttemptStatus.SUCCEEDED);
        }

        // 取锁后采样，等待行锁期间跨过固定截止的首次确认必须拒绝。
        LocalDateTime now = clock.sample().utcSecond();
        if (order.getOrderStatus() != OrderStatus.WAIT_PAY || order.getPaymentDeadlineAtUtc() == null
                || !now.isBefore(order.getPaymentDeadlineAtUtc()) || order.getOrderAmount() == null
                || order.getOrderAmount().signum() != 0 || !"CNY".equals(order.getCurrency())) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }

        PaymentAttempt attempt = new PaymentAttempt();
        attempt.setOrderId(orderId);
        attempt.setUserId(userId);
        attempt.setMerchantPaymentNo(merchantNo);
        attempt.setChannel("FREE");
        attempt.setAmountMinor(0L);
        attempt.setCurrency(order.getCurrency());
        attempt.setStatus(PaymentAttemptStatus.SUCCEEDED);
        attempt.setIdempotencyKey(merchantNo);
        attempt.setRequestHash(TradeFactIngress.sha256(merchantNo.getBytes(StandardCharsets.UTF_8)));
        attempt.setCreateTimeUtc(now);
        attempt.setUpdateTimeUtc(now);
        attempts.insert(attempt);
        if (orders.confirmFree(orderId, userId, attempt.getId(), now, clock.legacyLocalTime(now)) != 1) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
        return new FreeConfirmation(Long.toString(orderId), merchantNo, PaymentAttemptStatus.SUCCEEDED);
    }

    public record FreeConfirmation(String orderId, String merchantPaymentNo, PaymentAttemptStatus status) {
    }
}
