package com.nfu.pettravel.member;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Service
class MemberJourney {
    private final JdbcTemplate jdbc;

    MemberJourney(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Map<String, Object>> favorites(long user, long before) {
        return jdbc.queryForList("""
                SELECT f.id AS favoriteId,r.id,r.title,r.price,r.status,r.available_stock AS availableStock
                FROM user_favorite f JOIN camp_route r ON r.id=f.route_id
                WHERE f.user_id=? AND f.id<? AND r.is_deleted=0 ORDER BY f.id DESC LIMIT 50
                """, user, before);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void favorite(long owner, long route) {
        if (jdbc.queryForList("SELECT id FROM camp_route WHERE id=? AND is_deleted=0 AND status=1 FOR SHARE",
                Long.class, route).isEmpty()) {
            throw new BusinessException(ErrorCode.ROUTE_UNAVAILABLE);
        }
        // 原草稿的先查再插存在竞争，改由数据库唯一键确认重复提交。
        jdbc.update("""
                INSERT INTO user_favorite(id,user_id,route_id,created_at) VALUES (?,?,?,UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE id=user_favorite.id
                """, IdWorker.getId(), owner, route);
    }

    void removeFavorite(long user, long route) {
        jdbc.update("DELETE FROM user_favorite WHERE user_id=? AND route_id=?", user, route);
    }

    List<Notice> reminders(long owner, long before) {
        jdbc.update("""
                INSERT INTO member_notice(user_id,order_id,kind,message,created_at)
                SELECT o.user_id,o.id,'DEPARTURE','预约将在 24 小时内出发，请查看出行安排。',UTC_TIMESTAMP(6)
                FROM appointment_order o
                WHERE o.user_id=? AND o.is_deleted=0 AND o.order_status=1
                  AND o.session_starts_at>UTC_TIMESTAMP(6) AND o.session_starts_at<=UTC_TIMESTAMP(6)+INTERVAL 24 HOUR
                  AND NOT EXISTS(SELECT 1 FROM member_notice n WHERE n.user_id=o.user_id AND n.order_id=o.id
                                 AND n.kind='DEPARTURE')
                ORDER BY o.session_starts_at,o.id LIMIT 100
                ON DUPLICATE KEY UPDATE id=member_notice.id
                """, owner);
        return jdbc.query("""
                SELECT id,order_id,message,created_at,read_at FROM member_notice
                WHERE user_id=? AND id<? ORDER BY id DESC LIMIT 50
                """, (rs, row) -> new Notice(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, LocalDateTime.class), rs.getObject(5, LocalDateTime.class)), owner, before);
    }

    void readNotice(long owner, long id) {
        jdbc.update("UPDATE member_notice SET read_at=COALESCE(read_at,UTC_TIMESTAMP(6)) WHERE id=? AND user_id=?",
                id, owner);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void review(long owner, long orderId, int score, String comment) {
        Map<String, Object> order = jdbc.queryForList("""
                SELECT route_id,order_status FROM appointment_order WHERE id=? AND user_id=? AND is_deleted=0 FOR UPDATE
                """, orderId, owner).stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        if (((Number) order.get("order_status")).intValue() != 3) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "履约完成后才能发表评价");
        }
        jdbc.update("""
                INSERT INTO route_review(order_id,public_id,user_id,route_id,rating,comment,created_at,revised_at)
                VALUES (?,?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE rating=?,comment=?,revised_at=UTC_TIMESTAMP(6)
                """, orderId, IdWorker.getId(), owner, order.get("route_id"), score, comment, score, comment);
    }

    List<Review> routeReviews(long route, long before) {
        return jdbc.query("""
                SELECT public_id,rating,comment,revised_at FROM route_review
                WHERE route_id=? AND public_id<? ORDER BY public_id DESC LIMIT 20
                """, (rs, row) -> new Review(rs.getString(1), rs.getInt(2), rs.getString(3),
                rs.getObject(4, LocalDateTime.class)), route, before);
    }

    record Notice(String id, String orderId, String message, LocalDateTime createdAtUtc, LocalDateTime readAtUtc) { }
    record Review(String id, int rating, String comment, LocalDateTime revisedAtUtc) { }
}
