package com.nfu.pettravel.ops;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

@Service
class PetQualifications {
    private final JdbcTemplate jdbc;
    private final OperationAudit audit;

    PetQualifications(JdbcTemplate jdbc, OperationAudit audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public Qualification submit(long owner, long petId, String evidence) {
        // 审核、修改资质和场次预约均先锁宠物行，避免预约与资格撤销交错。
        requirePet(petId, owner, true);
        jdbc.update("""
                INSERT INTO pet_qualification(pet_id,revision,evidence_note,state,submitted_at)
                VALUES (?,1,?,'PENDING',UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE revision=revision+1,evidence_note=?,state='PENDING',
                    reviewer_id=NULL,decision_note=NULL,reviewed_at=NULL,submitted_at=UTC_TIMESTAMP(6)
                """, petId, evidence, evidence);
        credential(petId, 0);
        return find(petId);
    }

    Qualification mine(long owner, long petId) {
        requirePet(petId, owner, false);
        return find(petId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public Qualification review(long actor, long petId, int revision, boolean approve, String note) {
        requirePet(petId, null, true);
        int changed = jdbc.update("""
                UPDATE pet_qualification SET state=?, decision_note=?, reviewer_id=?, reviewed_at=UTC_TIMESTAMP(6)
                WHERE pet_id=? AND revision=? AND state='PENDING'
                """, approve ? "APPROVED" : "REJECTED", note, actor, petId, revision);
        if (changed != 1) {
            throw new BusinessException(ErrorCode.SESSION_OPERATION_CONFLICT, "资质申请已被处理或重新提交");
        }
        credential(petId, approve ? 1 : 0);
        audit.record(actor, approve ? "PET_QUALIFICATION_APPROVE" : "PET_QUALIFICATION_REJECT", petId);
        return find(petId);
    }

    List<Qualification> pending(long before) {
        return jdbc.query("""
                SELECT q.*,p.user_id,p.name FROM pet_qualification q JOIN pet_info p ON p.id=q.pet_id
                WHERE q.pet_id<? AND p.is_deleted=0 AND q.state='PENDING' ORDER BY q.pet_id DESC LIMIT 50
                """, this::qualification, before);
    }

    private Qualification find(long petId) {
        return jdbc.query("""
                SELECT q.*,p.user_id,p.name FROM pet_qualification q JOIN pet_info p ON p.id=q.pet_id
                WHERE q.pet_id=? AND p.is_deleted=0
                """, this::qualification, petId).stream().findFirst().orElse(null);
    }

    private void requirePet(long id, Long owner, boolean lock) {
        String sql = "SELECT user_id FROM pet_info WHERE id=? AND is_deleted=0" + (lock ? " FOR UPDATE" : "");
        Long actual = jdbc.queryForList(sql, Long.class, id).stream().findFirst().orElse(null);
        if (actual == null || (owner != null && !owner.equals(actual))) {
            throw new BusinessException(ErrorCode.PET_NOT_FOUND);
        }
    }

    private void credential(long petId, int state) {
        jdbc.update("UPDATE pet_info SET vaccine_status=?,update_time=CURRENT_TIMESTAMP WHERE id=?", state, petId);
    }

    private Qualification qualification(ResultSet rs, int row) throws SQLException {
        return new Qualification(rs.getString("pet_id"), rs.getString("user_id"), rs.getString("name"),
                rs.getInt("revision"), rs.getString("evidence_note"), rs.getString("state"),
                rs.getString("decision_note"), rs.getObject("submitted_at", LocalDateTime.class));
    }

    record Qualification(String petId, String userId, String petName, int revision, String evidence,
                         String state, String decision, LocalDateTime submittedAtUtc) { }
}
