package com.nfu.pettravel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.nfu.pettravel.enums.TradeOperationStatus;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 可恢复的外部交易命令。领取代次和可能已发送标记用于处理响应丢失。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Getter
@Setter
@TableName(value = "trade_operation", autoResultMap = true)
public class TradeOperation {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long orderId;
    private Long paymentId;
    private Long refundId;
    private String operationType;
    private String operationKey;
    private Integer generation;
    private TradeOperationStatus status;
    private Integer retryCount;
    private LocalDateTime nextAttemptAtUtc;
    private LocalDateTime leaseUntilUtc;
    private Long claimVersion;
    private Boolean mayHaveBeenSent;
    private String lastErrorCode;
    private LocalDateTime createTimeUtc;
    private LocalDateTime updateTimeUtc;
}
