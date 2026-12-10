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
}
