package com.nfu.pettravel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.nfu.pettravel.enums.TradeExceptionStatus;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 需要核对或人工处置的交易异常。相同异常证据按业务键去重。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Getter
@Setter
@TableName(value = "trade_exception", autoResultMap = true)
public class TradeException {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long orderId;
    private Long paymentId;
    private Long refundId;
    private Long factId;
    private String exceptionType;
    private String dedupeKey;
    private String previousStatus;
    private TradeExceptionStatus status;
    private LocalDateTime nextCheckAtUtc;
    private Long handledBy;
    private String detail;
    private LocalDateTime createTimeUtc;
    private LocalDateTime updateTimeUtc;
}
