package com.nfu.pettravel.support;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 工单开立按用户与请求标识幂等，客服回复与结案由同一条件更新提交。 */
@Service
class SupportTickets {
    private final JdbcTemplate jdbc;

    SupportTickets(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(rollbackFor = Exception.class)
    public Ticket create(long owner, UUID request, Long order, String subject, String description) {
        if (order != null && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM appointment_order WHERE id=? AND user_id=? AND is_deleted=0)
                """, Boolean.class, order, owner))) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        jdbc.update("""
                INSERT INTO support_ticket(id,user_id,order_id,request_key,subject,description,created_at)
                VALUES (?,?,?,?,?,?,UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE id=support_ticket.id
                """, IdWorker.getId(), owner, order, request.toString(), subject, description);
        Ticket ticket = jdbc.queryForObject("""
                SELECT * FROM support_ticket WHERE user_id=? AND request_key=? FOR UPDATE
                """, this::ticket, owner, request.toString());
        if (ticket == null || !subject.equals(ticket.subject()) || !description.equals(ticket.description())
                || !Objects.equals(order == null ? null : order.toString(), ticket.orderId())) {
            throw new BusinessException(ErrorCode.SUPPORT_CONFLICT);
        }
        return ticket;
    }

    List<Ticket> mine(long owner, long before) {
        return jdbc.query("SELECT * FROM support_ticket WHERE user_id=? AND id<? ORDER BY id DESC LIMIT 30",
                this::ticket, owner, before);
    }

    List<Ticket> queue(boolean resolved, long before) {
        return jdbc.query("""
                SELECT * FROM support_ticket WHERE state=? AND id<? ORDER BY id DESC LIMIT 30
                """, this::ticket, resolved ? "RESOLVED" : "OPEN", before);
    }

    @Transactional(rollbackFor = Exception.class)
    public Ticket reply(long operator, long id, String reply) {
        int updated = jdbc.update("""
                UPDATE support_ticket SET state='RESOLVED',reply=?,handled_by=?,handled_at=UTC_TIMESTAMP(6)
                WHERE id=? AND state='OPEN'
                """, reply, operator, id);
        Ticket ticket = jdbc.query("SELECT * FROM support_ticket WHERE id=?", this::ticket, id).stream()
                .findFirst().orElseThrow(() -> new BusinessException(ErrorCode.SUPPORT_NOT_FOUND));
        if (updated != 1 && (!Long.toString(operator).equals(ticket.handledBy()) || !reply.equals(ticket.reply()))) {
            throw new BusinessException(ErrorCode.SUPPORT_CONFLICT);
        }
        return ticket;
    }

    private Ticket ticket(ResultSet rs, int row) throws SQLException {
        return new Ticket(rs.getString("id"), rs.getString("user_id"), rs.getString("order_id"),
                rs.getString("subject"), rs.getString("description"), rs.getString("state"),
                rs.getString("reply"), rs.getString("handled_by"), rs.getObject("created_at", LocalDateTime.class),
                rs.getObject("handled_at", LocalDateTime.class));
    }

    record Ticket(String id, String userId, String orderId, String subject, String description, String state,
                  String reply, String handledBy, LocalDateTime createdAtUtc, LocalDateTime handledAtUtc) {
    }
}
