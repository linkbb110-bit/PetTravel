package com.nfu.pettravel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.PaymentPolicy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 携宠游订单记录表
 * @TableName appointment_order
 */
@TableName(value ="appointment_order", autoResultMap = true)
@Data
public class AppointmentOrder {
    /**
     * 订单ID (建议用雪花算法生成单号)
     */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /**
     * 下单人ID
     */
    private Long userId;

    /**
     * 出游宠物ID
     */
    private Long petId;

    /**
     * 预约的营地路线ID
     */
    private Long routeId;

    /** 新预约的库存归属；空值表示历史路线级订单。 */
    private Long sessionId;
    /** 服务端确认的成交金额，历史无凭据时保持为空。 */
    private BigDecimal orderAmount;
    /** 成交币种，如 CNY。 */
    private String currency;
    /** 预约时的 UTC 出发时间快照。 */
    private LocalDateTime sessionStartsAt;
    /** 预约时的 UTC 结束时间快照。 */
    private LocalDateTime sessionEndsAt;
    /** 预约时的路线名称，后续改名不影响历史订单。 */
    private String routeTitleSnapshot;
    /** 下单时确定的 UTC 支付截止，历史订单无依据时为空。 */
    private LocalDateTime paymentDeadlineAtUtc;
    /** 创建时确定交易归属，历史订单为空。 */
    private PaymentPolicy paymentPolicy;
    /** 关单原因，历史数据保留原值。 */
    private String closeReason;
    /** 获准应用到订单的付款流水，最多一笔。 */
    private Long appliedPaymentId;

    /**
     * 订单状态: 0-待支付, 1-已支付(预订成功), 2-已取消(超时或主动), 3-已核销/完成
     */
    private OrderStatus orderStatus;

    /**
     * 支付时间
     */
    private LocalDateTime payTime;

    /**
     * 创建时间(下单时间)
     */
    private LocalDateTime createTime;

    /**
     * 更新时间
     */
    private LocalDateTime updateTime;

    /**
     * 逻辑删除
     */
    private Integer isDeleted;
}
