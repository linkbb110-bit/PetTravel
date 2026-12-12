package com.nfu.pettravel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.nfu.pettravel.enums.PaymentAttemptStatus;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 一次支付尝试。商户支付号在重试和查单时保持不变。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Getter
@Setter
@TableName(value = "payment_attempt", autoResultMap = true)
public class PaymentAttempt {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long orderId;
    private Long userId;
    private String merchantPaymentNo;
    private String providerPaymentNo;
    private String providerAccount;
    private String channel;
    private Long amountMinor;
    private String currency;
    private PaymentAttemptStatus status;
    private String idempotencyKey;
    private String requestHash;
    private LocalDateTime providerPaidAtUtc;
    private LocalDateTime createTimeUtc;
    private LocalDateTime updateTimeUtc;
}
