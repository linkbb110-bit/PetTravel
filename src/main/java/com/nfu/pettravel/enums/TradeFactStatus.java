package com.nfu.pettravel.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

/**
 * 外部事实的消费状态。
 *
 * @author Codex
 * @date 2026/12/13
 */
public enum TradeFactStatus {
    /** 等待核对。 */
    PENDING("PENDING"),
    /** 正在核对。 */
    PROCESSING("PROCESSING"),
    /** 已核对并应用。 */
    SUCCEEDED("SUCCEEDED"),
    /** 达到人工处置条件。 */
    FAILED("FAILED");

    @EnumValue
    private final String value;

    TradeFactStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }
}
