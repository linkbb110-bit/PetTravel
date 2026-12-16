package com.nfu.pettravel.mapper;

import com.nfu.pettravel.entity.AppointmentOrder;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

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

    /**
     * 批量统计场次中阻止取消及改期的订单，包含已完成订单。
     */
    @Select("""
            <script>
            SELECT session_id, COUNT(*) AS active_orders
            FROM appointment_order
            WHERE is_deleted = 0 AND order_status IN (0, 1, 3)
              AND session_id IN
              <foreach collection="sessionIds" item="sessionId" open="(" separator="," close=")">
                #{sessionId}
              </foreach>
            GROUP BY session_id
            </script>
            """)
    List<SessionOrderCount> countActiveSessionOrders(@Param("sessionIds") List<Long> sessionIds);

    /** 场次和它的有效订单数量。 */
    record SessionOrderCount(long sessionId, long activeOrders) {
    }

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

    /** 对具有固定 UTC 截止的订单重新校验截止及状态。 */
    int closeExpiredFixed(@Param("orderId") long orderId, @Param("decisionUtc") LocalDateTime decisionUtc);

    /** 仅在持久化关单证据充分并且没有扣款事实时终止网关订单。 */
    int closeGatewayIfConfirmed(@Param("orderId") long orderId, @Param("reason") String reason,
                                @Param("operationKey") String operationKey);

    /**
     * 锁定本人未被删除的订单，供付款事务在取得锁后取时并判断重试。
     *
     * @param orderId 订单编号
     * @param userId 认证用户编号
     * @return 取得行锁后的当前订单，订单不可见时为空
     */
    AppointmentOrder lockOwnedOrder(@Param("orderId") long orderId, @Param("userId") long userId);

    /**
     * 原子支付本人仍在期限之内的待支付订单。
     *
     * @param orderId 订单编号
     * @param userId 认证用户编号
     * @param expiredCutoff 已到期订单创建时间的包含上界
     * @param decisionUtc 取得行锁后的 UTC 时间
     * @param paidAt 支付记录时间，按 DATETIME 秒精度传入
     * @return 实际付款的订单行数
     */
    int markPaid(@Param("orderId") long orderId, @Param("userId") long userId,
                 @Param("expiredCutoff") LocalDateTime expiredCutoff,
                 @Param("decisionUtc") LocalDateTime decisionUtc, @Param("paidAt") LocalDateTime paidAt);

    /** 锁定待履约订单，确保退款审核与履约用同一行锁串行。 */
    @Select("SELECT id FROM appointment_order WHERE id = #{orderId} AND is_deleted = 0 FOR UPDATE")
    Long lockForCompletion(@Param("orderId") long orderId);

    int confirmFree(@Param("orderId") long orderId, @Param("userId") long userId,
                    @Param("paymentId") long paymentId, @Param("decisionUtc") LocalDateTime decisionUtc,
                    @Param("paidAt") LocalDateTime paidAt);

    int cancelPaidFree(@Param("orderId") long orderId, @Param("userId") long userId,
                       @Param("decisionUtc") LocalDateTime decisionUtc);

    int closeAfterRefund(@Param("orderId") long orderId, @Param("refundId") long refundId,
                         @Param("decisionUtc") LocalDateTime decisionUtc);

    int markCompleted(@Param("orderId") long orderId);

    List<Long> findTimeoutOrderIds(@Param("deadline") LocalDateTime deadline, @Param("limit") int limit);

    List<Long> findFixedTimeoutOrderIds(@Param("decisionUtc") LocalDateTime decisionUtc, @Param("limit") int limit);

}




