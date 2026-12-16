package com.nfu.pettravel.ops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/** 审计记录采用受控动作名，避免记录用户隐私与原始请求。 */
@Repository
public class OperationAudit {
    private final JdbcTemplate jdbc;

    public OperationAudit(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(long actor, String action, long target) {
        jdbc.update("INSERT INTO operation_audit(operator_id,action,target_id,created_at) VALUES (?,?,?,UTC_TIMESTAMP(6))",
                actor, action, target);
    }

    List<Entry> recent(long before) {
        return jdbc.query("""
                SELECT id,operator_id,action,target_id,created_at FROM operation_audit
                WHERE id<? ORDER BY id DESC LIMIT 50
                """, (rs, row) -> new Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getObject(5, LocalDateTime.class)), before);
    }

    record Entry(String id, String operatorId, String action, String targetId, LocalDateTime createdAtUtc) { }
}
