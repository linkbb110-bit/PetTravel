package com.nfu.pettravel.mapper;

import com.nfu.pettravel.entity.AppointmentOrder;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
* @author 11707
* @description 针对表【appointment_order(携宠游订单记录表)】的数据库操作Mapper
* @createDate 2026-05-07 08:13:11
* @Entity com.nfu.pettravel.entity.AppointmentOrder
*/
public interface AppointmentOrderMapper extends BaseMapper<AppointmentOrder> {
    long countActiveBooking(@Param("userId") long userId, @Param("routeId") long routeId);

    /**
     * 查询仍按路线库存走生命周期的待付和已付订单。
     *
     * @param routeId 路线编号
     * @return 需要保留旧库存恢复能力的订单数
     */
    long countLegacyOpenOrders(@Param("routeId") long routeId);

    int cancelWaitPay(@Param("orderId") long orderId, @Param("userId") Long userId);

    /**
     * 关单时再次检查创建时间及待支付状态，避免使用已变化的候选记录。
     *
     * @param orderId 订单编号
     * @param expiredCutoff 已到期订单创建时间的包含上界
     * @return 实际关闭的订单行数
     */
    int closeExpiredWaitPay(@Param("orderId") long orderId,
                            @Param("expiredCutoff") LocalDateTime expiredCutoff);

    /**
     * 锁定本人未被删除的订单，供付款事务在取得锁后取时并判断重试。
     *
     * @param orderId 订单编号
     * @param userId 认证用户编号
     * @return 当前状态编码，订单不可见时为空
     */
    Integer lockOwnedOrderStatus(@Param("orderId") long orderId, @Param("userId") long userId);

    /**
     * 原子支付本人仍在期限之内的待支付订单。
     *
     * @param orderId 订单编号
     * @param userId 认证用户编号
     * @param expiredCutoff 已到期订单创建时间的包含上界
     * @param paidAt 支付记录时间，按 DATETIME 秒精度传入
     * @return 实际付款的订单行数
     */
    int markPaid(@Param("orderId") long orderId, @Param("userId") long userId,
                 @Param("expiredCutoff") LocalDateTime expiredCutoff, @Param("paidAt") LocalDateTime paidAt);

    int markCompleted(@Param("orderId") long orderId);

    List<Long> findTimeoutOrderIds(@Param("deadline") LocalDateTime deadline, @Param("limit") int limit);

}




