package com.nfu.pettravel.service;

public interface InventoryTaskService {
    void createReservationConfirmTask(long orderId, long routeId);

    void markReservationConfirmed(long orderId);

    void recordBookingRollback(long orderId, long routeId, String reason);

    void createOrderReleaseTask(long orderId, long routeId);

    /**
     * 在独立的事务中检查释放任务，供提交回调确认取消事务的结果。
     *
     * @param orderId 订单编号
     * @return 数据库中存在已提交的释放任务时为 true
     */
    boolean hasCommittedOrderReleaseTask(long orderId);

    void markOrderReleased(long orderId);

    void requestRouteReconciliation(long routeId);

    /** 与场次订单写入同一事务，提交后确认 Redis 预扣。 */
    void createSessionReservationConfirmTask(long orderId, long routeId, long sessionId);

    /** 用独立事务登记场次预扣恢复，以便重试已回滚或提交结果不明的预约。 */
    void recordSessionBookingRollback(long orderId, long routeId, long sessionId, String reason);

    /** 与场次取消写入同一事务，提交后同步 Redis 可用名额。 */
    void createSessionOrderReleaseTask(long orderId, long routeId, long sessionId);

    /** 标记该场次的订单释放任务成功。 */
    void markSessionOrderReleased(long orderId, long sessionId);

    /** 请求对单个场次执行持久化库存对账。 */
    void requestSessionReconciliation(long routeId, long sessionId);
}
