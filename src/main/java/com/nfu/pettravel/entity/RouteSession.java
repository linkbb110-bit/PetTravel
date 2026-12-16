package com.nfu.pettravel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.nfu.pettravel.enums.RouteSessionStatus;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 路线的一个可独立计价和扣减库存的活动场次。
 *
 * @author Codex
 * @date 2026/12/11
 */
@Data
@TableName(value = "route_session", autoResultMap = true)
public class RouteSession {
    /** 独立库存的主键。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    /** 所属路线，建立后保持不变。 */
    private Long routeId;
    /** UTC 出发时间，秒精度。 */
    private LocalDateTime startsAt;
    /** UTC 结束时间，秒精度，时段右端不占用。 */
    private LocalDateTime endsAt;
    /** UTC 预约截止时刻，到达时刻即不可新增预约。 */
    private LocalDateTime bookingDeadlineAt;
    /** 一只宠物的人民币价格。 */
    private BigDecimal price;
    /** 场次的总名额。 */
    private Integer totalStock;
    /** MySQL 当前可用名额。 */
    private Integer availableStock;
    /** 运营状态，可售性还需判断时间和库存。 */
    private RouteSessionStatus status;
    /** 场次 Redis 库存曾完成初始化；写入时仍须验证实际 Key。 */
    private Boolean inventoryReady;
    /** 库存和运营编辑共用的版本号。 */
    private Long version;
    /** UTC 创建时刻。 */
    private LocalDateTime createTime;
    /** UTC 最近修改时刻。 */
    private LocalDateTime updateTime;
}
