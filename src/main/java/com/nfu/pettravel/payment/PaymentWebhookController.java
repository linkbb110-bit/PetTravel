package com.nfu.pettravel.payment;

import com.nfu.pettravel.payment.gateway.PaymentGateway;
import com.nfu.pettravel.payment.gateway.PaymentGateway.Observation;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * 模拟渠道签名回调入口。成功 ACK 以收件事务提交为边界，履约由后台完成。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Slf4j
@RestController
public class PaymentWebhookController {
    private static final int MAX_BODY_BYTES = 16384;
    private final ObjectProvider<PaymentGateway> gateway;
    private final TradeFactIngress inbox;

    public PaymentWebhookController(ObjectProvider<PaymentGateway> gateway, TradeFactIngress inbox) {
        this.gateway = gateway;
        this.inbox = inbox;
    }

    @PostMapping(path = "/api/payments/webhooks/simulator", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> receive(
            HttpServletRequest request,
            @RequestHeader(name = "X-Payment-Timestamp", required = false) String timestamp,
            @RequestHeader(name = "X-Payment-Signature", required = false) String signature) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body("PAYLOAD_TOO_LARGE");
        }
        PaymentGateway verifier = gateway.getIfAvailable();
        if (verifier == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body("TEMPORARY_FAILURE");
        }
        Observation observation;
        try {
            observation = verifier.verifyCallback(body, timestamp, signature);
        } catch (IllegalArgumentException invalidSignature) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("INVALID_SIGNATURE");
        }
        try {
            inbox.persist(observation, "WEBHOOK", TradeFactIngress.sha256(body));
        } catch (DataAccessException | TransactionException unavailable) {
            // 只记录阶段及错误类型，渠道会根据非成功 ACK 重发原事件。
            log.warn("模拟渠道证据提交失败，错误类型 {}", unavailable.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body("TEMPORARY_FAILURE");
        }
        return ResponseEntity.ok("SUCCESS");
    }
}
