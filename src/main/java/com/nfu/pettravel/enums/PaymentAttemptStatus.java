package com.nfu.pettravel.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

/**
 * 支付尝试的交易状态，与订单履约状态分离。
 *
 * @author Codex
 * @date 2026/12/13
 */
public enum PaymentAttemptStatus {
    /** 已经持久化创建意图。 */
    CREATE_PENDING("CREATE_PENDING"),
    /** 渠道确认仍可支付。 */
    OPEN("OPEN"),
    /** 渠道结果暂未确定。 */
    UNKNOWN("UNKNOWN"),
    /** 渠道确认不会产生后续支付。 */
    CLOSED("CLOSED"),
    /** 渠道确认未收费且尝试失败。 */
    FAILED("FAILED"),
    /** 已确认支付或零元结算。 */
    SUCCEEDED("SUCCEEDED");

    @EnumValue
    private final String value;

    PaymentAttemptStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }
}
