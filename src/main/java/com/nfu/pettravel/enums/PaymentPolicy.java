package com.nfu.pettravel.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

/**
 * 订单创建时固定的交易策略。历史订单的数据库策略为空。
 *
 * @author Codex
 * @date 2026/12/13
 */
public enum PaymentPolicy {
    /** 既有演示支付。 */
    DEMO("DEMO"),
    /** 经模拟网关创建和核对支付。 */
    GATEWAY("GATEWAY"),
    /** 零元订单，使用独立确认。 */
    FREE("FREE");

    @EnumValue
    private final String value;

    PaymentPolicy(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }
}
