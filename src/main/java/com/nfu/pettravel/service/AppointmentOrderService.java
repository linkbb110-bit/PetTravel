package com.nfu.pettravel.service;

import com.nfu.pettravel.entity.AppointmentOrder;
import com.baomidou.mybatisplus.extension.service.IService;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.List;

/**
* @author 11707
* @description 针对表【appointment_order(携宠游订单记录表)】的数据库操作Service
* @createDate 2026-05-07 08:13:11
*/
public interface AppointmentOrderService extends IService<AppointmentOrder> {
    int OWNED_ORDERS_PAGE_SIZE = 20;

    List<AppointmentOrder> listOwnedOrders(long userId, Long before);

    /**
     * 确认本人订单的演示支付，已付或已核销订单的重试直接确认成功。
     *
     * @param orderId 订单编号
     * @param userId 认证用户编号
     * @return 支付确认成功时为 true
     * @throws com.nfu.pettravel.exception.BusinessException 订单不可见、不可支付或已到截止时
     */
    boolean pay(long orderId, long userId);

    boolean complete(long orderId);

    void exportTimeoutOrders(HttpServletResponse response) throws IOException;

}
