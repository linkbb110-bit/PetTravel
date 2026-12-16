package com.nfu.pettravel.ops;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.service.SysUserService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

@Service
class OperationsService {
    private final JdbcTemplate jdbc;
    private final SysUserService users;
    private final OperationAudit audit;

    OperationsService(JdbcTemplate jdbc, SysUserService users, OperationAudit audit) {
        this.jdbc = jdbc;
        this.users = users;
        this.audit = audit;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Dashboard dashboard(int days) {
        LocalDateTime until = LocalDateTime.now(ZoneOffset.UTC).withNano(0);
        LocalDateTime since = until.minusDays(days);
        ZoneId legacy = ZoneId.systemDefault();
        LocalDateTime localStart = since.atOffset(ZoneOffset.UTC).atZoneSameInstant(legacy).toLocalDateTime();
        LocalDateTime localEnd = until.atOffset(ZoneOffset.UTC).atZoneSameInstant(legacy).toLocalDateTime();
        long people = count("SELECT COUNT(*) FROM sys_user WHERE is_deleted=0 AND create_time>=? AND create_time<?",
                localStart, localEnd);
        long orders = count("SELECT COUNT(*) FROM appointment_order WHERE is_deleted=0 AND create_time>=? AND create_time<?",
                localStart, localEnd);
        long paid = count("""
                SELECT COALESCE(SUM(amount_minor),0) FROM payment_attempt
                WHERE status='SUCCEEDED' AND provider_paid_at_utc>=? AND provider_paid_at_utc<?
                """, since, until);
        long refunds = count("""
                SELECT COALESCE(SUM(amount_minor),0) FROM refund_order
                WHERE status='SUCCEEDED' AND provider_refunded_at_utc>=? AND provider_refunded_at_utc<?
                """, since, until);
        long review = count("SELECT COUNT(*) FROM refund_order WHERE status='REQUESTED'");
        long tickets = count("SELECT COUNT(*) FROM support_ticket WHERE state='OPEN'");
        var hot = jdbc.query("""
                SELECT r.id,r.title,COUNT(*) AS bookings FROM appointment_order o
                JOIN camp_route r ON r.id=o.route_id
                WHERE o.is_deleted=0 AND o.order_status<>2 AND o.create_time>=? AND o.create_time<?
                GROUP BY r.id,r.title ORDER BY bookings DESC,r.id DESC LIMIT 8
                """, (rs, row) -> new PopularRoute(rs.getString(1), rs.getString(2), rs.getLong(3)), localStart, localEnd);
        long future = count("SELECT COUNT(*) FROM route_session WHERE starts_at>=? AND status=1", until);
        BigDecimal refundPercent = paid == 0 ? null : BigDecimal.valueOf(refunds).movePointRight(2)
                .divide(BigDecimal.valueOf(paid), 2, RoundingMode.HALF_UP);
        return new Dashboard(since, until, people, orders, paid, refunds, refundPercent, review, tickets, future, hot);
    }

    List<Map<String, Object>> users(String search, long before) {
        return jdbc.queryForList("""
                SELECT id,username,role_type AS role,status,create_time AS createdAt FROM sys_user
                WHERE is_deleted=0 AND id<? AND LOCATE(?,username)>0 ORDER BY id DESC LIMIT 50
                """, before, search);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void updateUser(long actor, long target, boolean enabled, UserRole role) {
        if (actor == target) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "请由另一位管理员调整本账号");
        }
        // 串行化停用和撤权，防止两个管理员并发撤销对方而失去管理入口。
        jdbc.queryForObject("SELECT id FROM operation_admin_guard WHERE id=1 FOR UPDATE", Integer.class);
        if (count("SELECT COUNT(*) FROM sys_user WHERE id=? AND role_type=1 AND status=1 AND is_deleted=0", actor) != 1) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        if (count("SELECT COUNT(*) FROM sys_user WHERE id=? AND is_deleted=0", target) != 1) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "用户不存在");
        }
        if (users.setUserEnabled(target, enabled)) {
            audit.record(actor, enabled ? "USER_ENABLE" : "USER_DISABLE", target);
        }
        if (users.changeUserRole(target, role)) {
            audit.record(actor, role == UserRole.ADMIN ? "USER_GRANT_ADMIN" : "USER_REVOKE_ADMIN", target);
        }
    }

    List<Map<String, Object>> pets(Long owner, long before) {
        return jdbc.queryForList("""
                SELECT id,user_id AS userId,name,breed,age,vaccine_status AS vaccineStatus FROM pet_info
                WHERE is_deleted=0 AND id<? AND (? IS NULL OR user_id=?) ORDER BY id DESC LIMIT 50
                """, before, owner, owner);
    }

    List<Map<String, Object>> routes(long before) {
        return jdbc.queryForList("""
                SELECT id,title,price,status,total_stock AS totalStock,available_stock AS availableStock FROM camp_route
                WHERE is_deleted=0 AND id<? ORDER BY id DESC LIMIT 50
                """, before);
    }

    List<Map<String, Object>> orders(Long session, Long owner, long before) {
        return jdbc.queryForList("""
                SELECT o.id,o.user_id AS userId,o.pet_id AS petId,o.session_id AS sessionId,
                    o.order_status AS status,o.order_amount AS amount,o.create_time AS createdAt,
                    COALESCE(o.route_title_snapshot,r.title) AS routeTitle
                FROM appointment_order o LEFT JOIN camp_route r ON r.id=o.route_id
                WHERE o.is_deleted=0 AND o.id<? AND (? IS NULL OR o.session_id=?)
                    AND (? IS NULL OR o.user_id=?) ORDER BY o.id DESC LIMIT 50
                """, before, session, session, owner, owner);
    }

    private long count(String statement, Object... parameters) {
        Long result = jdbc.queryForObject(statement, Long.class, parameters);
        return result == null ? 0L : result;
    }

    record Dashboard(LocalDateTime fromUtc, LocalDateTime untilUtc, long newUsers, long orders, long paidMinor,
                     long refundedMinor, BigDecimal refundPercent, long pendingRefunds, long openTickets,
                     long futureSessions, List<PopularRoute> popularRoutes) { }
    record PopularRoute(String routeId, String title, long bookings) { }
}
