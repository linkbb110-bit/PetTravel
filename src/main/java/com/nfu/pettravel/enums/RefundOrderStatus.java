package com.nfu.pettravel.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

/**
 * 退款申请和渠道退回状态。
 *
 * @author Codex
 * @date 2026/12/13
 */
public enum RefundOrderStatus {
    /** 等待管理员审核。 */
    REQUESTED("REQUESTED"),
    /** 审核未通过。 */
    REJECTED("REJECTED"),
    /** 审核通过且等待发出。 */
    APPROVED("APPROVED"),
    /** 渠道已受理。 */
    SUBMITTED("SUBMITTED"),
    /** 渠道结果暂未确定。 */
    UNKNOWN("UNKNOWN"),
    /** 渠道已确认退回资金。 */
    SUCCEEDED("SUCCEEDED"),
    /** 渠道已确认未退回资金。 */
    FAILED("FAILED");

    @EnumValue
    private final String value;

    RefundOrderStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }
}
