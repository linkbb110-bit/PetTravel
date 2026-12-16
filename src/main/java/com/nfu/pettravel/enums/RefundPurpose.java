package com.nfu.pettravel.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

/**
 * 退款成功后的订单联动规则由退款用途决定。
 *
 * @author Codex
 * @date 2026/12/13
 */
public enum RefundPurpose {
    /** 已付订单的整单退订。 */
    ORDER_CANCELLATION("ORDER_CANCELLATION"),
    /** 异常扣款的原路返还。 */
    EXCEPTION_REFUND("EXCEPTION_REFUND");

    @EnumValue
    private final String value;

    RefundPurpose(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }
}
