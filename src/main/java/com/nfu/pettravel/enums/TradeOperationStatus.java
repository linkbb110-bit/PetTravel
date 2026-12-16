package com.nfu.pettravel.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

/**
 * 外部交易命令的任务状态。
 *
 * @author Codex
 * @date 2026/12/13
 */
public enum TradeOperationStatus {
    /** 等待领取。 */
    PENDING("PENDING"),
    /** 已领取并设置租约。 */
    PROCESSING("PROCESSING"),
    /** 命令处理完成。 */
    SUCCEEDED("SUCCEEDED"),
    /** 达到人工处置条件。 */
    FAILED("FAILED");

    @EnumValue
    private final String value;

    TradeOperationStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }
}
