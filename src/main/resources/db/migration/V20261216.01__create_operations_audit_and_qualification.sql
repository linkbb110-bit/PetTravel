CREATE TABLE operation_admin_guard (id TINYINT PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO operation_admin_guard(id) VALUES (1);

CREATE TABLE operation_audit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    operator_id BIGINT NOT NULL,
    action VARCHAR(48) CHARACTER SET ascii NOT NULL,
    target_id BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_operation_audit_time (created_at,id)
) ENGINE=InnoDB;

CREATE TABLE pet_qualification (
    pet_id BIGINT PRIMARY KEY,
    revision INT NOT NULL,
    evidence_note VARCHAR(300) NOT NULL,
    state VARCHAR(12) CHARACTER SET ascii NOT NULL,
    decision_note VARCHAR(300),
    reviewer_id BIGINT,
    submitted_at DATETIME(6) NOT NULL,
    reviewed_at DATETIME(6),
    KEY idx_qualification_review (state,pet_id),
    CONSTRAINT fk_qualification_pet FOREIGN KEY (pet_id) REFERENCES pet_info(id),
    CONSTRAINT ck_qualification_state CHECK (state IN ('PENDING','APPROVED','REJECTED','INVALIDATED'))
) ENGINE=InnoDB;
