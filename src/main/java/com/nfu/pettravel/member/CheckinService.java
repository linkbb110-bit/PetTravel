package com.nfu.pettravel.member;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.ops.OperationAudit;
import com.nfu.pettravel.service.AppointmentOrderService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;

@Service
class CheckinService {
    private final JdbcTemplate jdbc;
    private final AppointmentOrderService orders;
    private final OperationAudit audit;
    private final byte[] key;

    CheckinService(JdbcTemplate jdbc, AppointmentOrderService orders, OperationAudit audit,
                   @Value("${pettravel.jwt.secret}") String secret) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.audit = audit;
        this.key = secret.getBytes(StandardCharsets.UTF_8);
    }

    Pass pass(long user, long id) {
        var rows = jdbc.query("""
                SELECT user_id,order_status,session_starts_at,session_ends_at FROM appointment_order
                WHERE id=? AND user_id=? AND is_deleted=0
                """, (rs, row) -> new Order(rs.getLong(1), rs.getInt(2), rs.getObject(3, LocalDateTime.class),
                rs.getObject(4, LocalDateTime.class)), id, user);
        Order order = rows.stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        if (order.status() != 1 || order.start() == null || !LocalDateTime.now(ZoneOffset.UTC).isBefore(end(order))) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "当前订单没有可用的签到凭证");
        }
        return new Pass(id + "." + HexFormat.of().formatHex(sign(id, order.owner())),
                order.start().minusHours(1), end(order));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public String redeem(long operator, String token) {
        String[] parts = token.split("\\.", 2);
        final long orderId;
        try {
            orderId = Long.parseLong(parts[0]);
        } catch (NumberFormatException invalid) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
        var rows = jdbc.query("""
                SELECT user_id,order_status,session_starts_at,session_ends_at FROM appointment_order
                WHERE id=? AND is_deleted=0 FOR UPDATE
                """, (rs, row) -> new Order(rs.getLong(1), rs.getInt(2), rs.getObject(3, LocalDateTime.class),
                rs.getObject(4, LocalDateTime.class)), orderId);
        Order order = rows.stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        if (!MessageDigest.isEqual(sign(orderId, order.owner()), HexFormat.of().parseHex(parts[1]))) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "签到凭证无效");
        }
        // 重放已提交的核销结果。未核销时，时间与冻结条件都需重新检查。
        if (!jdbc.queryForList("SELECT order_id FROM appointment_checkin WHERE order_id=?", Long.class, orderId).isEmpty()) {
            return Long.toString(orderId);
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (order.start() == null || now.isBefore(order.start().minusHours(1)) || !now.isBefore(end(order))) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "当前不在签到时段");
        }
        orders.complete(orderId);
        jdbc.update("INSERT INTO appointment_checkin(order_id,operator_id,checked_in_at) VALUES (?,?,UTC_TIMESTAMP(6))",
                orderId, operator);
        audit.record(operator, "ORDER_CHECKIN", orderId);
        return Long.toString(orderId);
    }

    private byte[] sign(long id, long owner) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(("pettravel-checkin-v1:" + id + ":" + owner).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("无法生成签到凭证", failure);
        }
    }

    private LocalDateTime end(Order order) {
        return order.end().plusHours(2);
    }

    private record Order(long owner, int status, LocalDateTime start, LocalDateTime end) { }
    record Pass(String code, LocalDateTime availableFromUtc, LocalDateTime expiresAtUtc) { }
}
