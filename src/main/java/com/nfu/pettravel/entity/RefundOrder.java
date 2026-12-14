package com.nfu.pettravel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.nfu.pettravel.enums.RefundOrderStatus;
import com.nfu.pettravel.enums.RefundPurpose;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 原支付的整单退款。退款重试继续使用已持久化的商户退款号。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Getter
@Setter
@TableName(value = "refund_order", autoResultMap = true)
public class RefundOrder {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long orderId;
    private Long paymentId;
    private String merchantRefundNo;
    private String providerRefundNo;
    private String providerAccount;
    private String channel;
    private Long amountMinor;
    private String currency;
    private RefundOrderStatus status;
    private RefundPurpose purpose;
    private Long requestedBy;
    private Long reviewedBy;
    private String reasonCode;
    private String idempotencyKey;
    private String requestHash;
    private LocalDateTime reviewedAtUtc;
    private LocalDateTime providerRefundedAtUtc;
    /** 已确认未退款后，运营审计解冻的 UTC 时间。 */
    private LocalDateTime unfrozenAtUtc;
    private LocalDateTime createTimeUtc;
    private LocalDateTime updateTimeUtc;
}
