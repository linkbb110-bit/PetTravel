package com.nfu.pettravel.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 场次运营状态，编码持久化于 route_session。
 *
 * @author Codex
 * @date 2026/12/11
 */
public enum RouteSessionStatus {
    /** 草稿，仅管理员可见并可修改日程。 */
    DRAFT(0),
    /** 已发布，需同时满足时限、路线状态和库存条件才能预约。 */
    PUBLISHED(1),
    /** 停止新预约，已有订单仍保留履约及取消规则。 */
    SALES_STOPPED(2),
    /** 已取消，不再开放预约。 */
    CANCELLED(3),
    /** 已结束，不再开放预约。 */
    FINISHED(4);

    @EnumValue
    private final int code;

    RouteSessionStatus(int code) {
        this.code = code;
    }

    @JsonValue
    public int getCode() {
        return code;
    }

    /**
     * 判断状态边是否存在，时间、库存及已有订单由事务内业务校验落实。
     *
     * @param target 请求的目标状态
     * @return 状态转换可继续校验时为 true
     */
    public boolean canTransitionTo(RouteSessionStatus target) {
        return switch (this) {
            case DRAFT -> target == PUBLISHED || target == CANCELLED;
            case PUBLISHED -> target == SALES_STOPPED || target == CANCELLED || target == FINISHED;
            case SALES_STOPPED -> target == PUBLISHED || target == CANCELLED || target == FINISHED;
            case CANCELLED, FINISHED -> false;
        };
    }
}
