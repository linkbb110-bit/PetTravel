package com.nfu.pettravel.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.service.AppointmentOrderService;
import com.nfu.pettravel.service.OrderPaymentWindow;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Service
@Slf4j
public class AppointmentOrderServiceImpl
        extends ServiceImpl<AppointmentOrderMapper, AppointmentOrder>
        implements AppointmentOrderService {

    private final OrderPaymentWindow paymentWindow;

    public AppointmentOrderServiceImpl(OrderPaymentWindow paymentWindow) {
        this.paymentWindow = paymentWindow;
    }

    @Override
    public List<AppointmentOrder> listOwnedOrders(long userId, Long before) {
        return list(new LambdaQueryWrapper<AppointmentOrder>()
                .select(AppointmentOrder::getId, AppointmentOrder::getPetId, AppointmentOrder::getRouteId,
                        AppointmentOrder::getOrderStatus, AppointmentOrder::getCreateTime, AppointmentOrder::getSessionId,
                        AppointmentOrder::getSessionStartsAt, AppointmentOrder::getSessionEndsAt,
                        AppointmentOrder::getOrderAmount, AppointmentOrder::getCurrency,
                        AppointmentOrder::getRouteTitleSnapshot, AppointmentOrder::getPaymentDeadlineAtUtc,
                        AppointmentOrder::getPaymentPolicy)
                .eq(AppointmentOrder::getUserId, userId)
                .eq(AppointmentOrder::getIsDeleted, 0)
                .lt(before != null, AppointmentOrder::getId, before)
                .orderByDesc(AppointmentOrder::getId)
                .last("LIMIT " + (OWNED_ORDERS_PAGE_SIZE + 1)));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean pay(long orderId, long userId) {
        AppointmentOrderMapper mapper = getBaseMapper();
        AppointmentOrder order = mapper.lockOwnedOrder(orderId, userId);
        if (order == null) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
        if (!paymentWindow.permitsDemoPayment(order.getPaymentPolicy())) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "该订单不支持演示支付");
        }
        if (order.getOrderStatus() == OrderStatus.PAID || order.getOrderStatus() == OrderStatus.COMPLETED) {
            return true;
        }

        // 锁等待可能跨过支付截止，取得行锁后才采样时钟。
        OrderPaymentWindow.PaymentTime decision = paymentWindow.sample();
        if (mapper.markPaid(orderId, userId, paymentWindow.historicalCutoff(decision),
                decision.utcSecond(), decision.localTime().truncatedTo(ChronoUnit.SECONDS)) != 1) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
        return true;
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean complete(long orderId) {
        AppointmentOrderMapper mapper = getBaseMapper();
        // 显式取锁后再读取冻结状态。等待锁期间，退款审核可能已经提交。
        if (mapper.lockForCompletion(orderId) == null || mapper.markCompleted(orderId) != 1) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
        return true;
    }

    @Override
    public void exportTimeoutOrders(HttpServletResponse response) throws IOException {
        List<AppointmentOrder> orders = list(new LambdaQueryWrapper<AppointmentOrder>()
                .eq(AppointmentOrder::getOrderStatus, OrderStatus.CANCELLED));

        Path temporaryFile = Files.createTempFile("pettravel-timeout-orders-", ".xlsx");
        try {
            SXSSFWorkbook workbook = new SXSSFWorkbook(100);
            workbook.setCompressTempFiles(true);
            try (workbook;
                 OutputStream temporaryOutput = Files.newOutputStream(temporaryFile)) {
                Sheet sheet = workbook.createSheet("超时订单报表");
                Row header = sheet.createRow(0);
                header.createCell(0).setCellValue("订单编号");
                header.createCell(1).setCellValue("用户ID");
                header.createCell(2).setCellValue("路线ID");
                header.createCell(3).setCellValue("状态");

                for (int index = 0; index < orders.size(); index++) {
                    AppointmentOrder order = orders.get(index);
                    Row row = sheet.createRow(index + 1);
                    row.createCell(0).setCellValue(order.getId().toString());
                    row.createCell(1).setCellValue(order.getUserId());
                    row.createCell(2).setCellValue(order.getRouteId());
                    row.createCell(3).setCellValue("已取消");
                }
                workbook.write(temporaryOutput);
            } finally {
                workbook.dispose();
            }

            response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            response.setHeader("Content-Disposition", "attachment;filename=timeout_orders.xlsx");
            response.setContentLengthLong(Files.size(temporaryFile));
            ServletOutputStream outputStream = response.getOutputStream();
            Files.copy(temporaryFile, outputStream);
            outputStream.flush();
        } finally {
            try {
                Files.deleteIfExists(temporaryFile);
            } catch (IOException cleanupFailure) {
                temporaryFile.toFile().deleteOnExit();
                log.warn("Failed to delete temporary order export: {}", temporaryFile);
            }
        }
    }
}
