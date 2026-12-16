package com.nfu.pettravel.service;

/**
 * 取消结果，以及需要同步的路线或场次库存归属。
 */
public record CancelledOrder(boolean cancelled, long orderId, long routeId, Long sessionId) {
    public static CancelledOrder alreadyHandled(long orderId, long routeId, Long sessionId) {
        return new CancelledOrder(false, orderId, routeId, sessionId);
    }

    public static CancelledOrder cancelled(long orderId, long routeId, Long sessionId) {
        return new CancelledOrder(true, orderId, routeId, sessionId);
    }
}
