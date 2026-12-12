package com.nfu.pettravel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.nfu.pettravel.enums.TradeFactStatus;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 已验证的外部事实。事实字段供重放，处理状态和租约独立于原始证据。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Getter
@Setter
@TableName(value = "trade_fact_inbox", autoResultMap = true)
public class TradeFact {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private String channel;
    private String providerAccount;
    private String source;
    private String factKey;
    private String digest;
    private String eventType;
    private String eventStatus;
    private Long orderId;
    private String merchantPaymentNo;
    private String providerPaymentNo;
    private String merchantRefundNo;
    private String providerRefundNo;
    private Long amountMinor;
    private String currency;
    private LocalDateTime occurredAtUtc;
    private LocalDateTime receivedAtUtc;
    private TradeFactStatus status;
    private Integer retryCount;
    private LocalDateTime nextAttemptAtUtc;
    private LocalDateTime leaseUntilUtc;
    private Long claimVersion;
    private String lastErrorCode;
    private LocalDateTime updateTimeUtc;
}
