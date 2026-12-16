package com.nfu.pettravel.payment.gateway;

import java.time.Instant;

/** 外部交易边界，调用结果为可持久化的事实，传输失败不代表渠道交易失败。 */
public interface PaymentGateway {
    Observation createPayment(PaymentCommand command);

    Observation queryPayment(PaymentCommand command);

    Observation closePayment(PaymentCommand command);

    Observation requestRefund(RefundCommand command);

    Observation queryRefund(RefundCommand command);

    Observation verifyCallback(byte[] rawBody, String timestamp, String signature);

    String providerAccount();

    default String checkoutUrl(String merchantPaymentNo) {
        return null;
    }

    record PaymentCommand(String merchantPaymentNo, long orderId, long amountMinor, String currency) {
    }

    record RefundCommand(String merchantRefundNo, String merchantPaymentNo, long orderId,
                         long amountMinor, String currency) {
    }

    record Observation(String eventId, String providerAccount, String eventType, String eventStatus,
                       Long orderId, String merchantPaymentNo, String providerPaymentNo,
                       String merchantRefundNo, String providerRefundNo, Long amountMinor,
                       String currency, Instant occurredAt) {
    }

    class Unavailable extends RuntimeException {
        public Unavailable(String message) {
            super(message);
        }

        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
