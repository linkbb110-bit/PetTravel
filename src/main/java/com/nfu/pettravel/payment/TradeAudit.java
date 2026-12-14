package com.nfu.pettravel.payment;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 记录已经授权的运营操作。与对应的交易状态更新一并提交。
 *
 * @author Codex
 * @date 2026/12/14
 */
@Component
class TradeAudit {
    private final JdbcTemplate jdbc;

    TradeAudit(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void record(long actorId, long orderId, long objectId, String action, String reason,
                       LocalDateTime occurredAt) {
        jdbc.update("""
                INSERT INTO trade_action_audit (actor_id, order_id, object_id, action_code, reason_code, occurred_at_utc)
                VALUES (?, ?, ?, ?, ?, ?)
                """, actorId, orderId, objectId, action, reason, occurredAt);
    }
}
