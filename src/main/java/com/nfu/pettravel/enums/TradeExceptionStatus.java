package com.nfu.pettravel.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

/**
 * 异常交易的处置状态。
 *
 * @author Codex
 * @date 2026/12/13
 */
public enum TradeExceptionStatus {
    /** 仍可通过自动对账核对。 */
    OPEN("OPEN"),
    /** 已有可信证据完成处置。 */
    RESOLVED("RESOLVED"),
    /** 需要人工核对资金证据。 */
    MANUAL_REVIEW("MANUAL_REVIEW");

    @EnumValue
    private final String value;

    TradeExceptionStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }
}
