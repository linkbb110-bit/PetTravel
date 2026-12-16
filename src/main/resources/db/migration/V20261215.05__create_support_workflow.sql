CREATE TABLE support_ticket (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    order_id BIGINT NULL,
    request_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject VARCHAR(80) NOT NULL,
    description VARCHAR(1000) NOT NULL,
    state VARCHAR(12) CHARACTER SET ascii NOT NULL DEFAULT 'OPEN',
    reply VARCHAR(1000) NULL,
    handled_by BIGINT NULL,
    created_at DATETIME(6) NOT NULL,
    handled_at DATETIME(6) NULL,
    UNIQUE KEY uk_support_ticket_request (user_id, request_key),
    KEY idx_support_queue (state, id),
    KEY idx_support_owner (user_id, id),
    CONSTRAINT fk_support_ticket_user FOREIGN KEY (user_id) REFERENCES sys_user(id),
    CONSTRAINT fk_support_ticket_order FOREIGN KEY (order_id) REFERENCES appointment_order(id),
    CONSTRAINT fk_support_ticket_handler FOREIGN KEY (handled_by) REFERENCES sys_user(id),
    CONSTRAINT ck_support_ticket_state CHECK (state IN ('OPEN', 'RESOLVED')),
    CONSTRAINT ck_support_ticket_reply CHECK (
        (state='OPEN' AND reply IS NULL AND handled_by IS NULL AND handled_at IS NULL)
        OR (state='RESOLVED' AND reply IS NOT NULL AND handled_by IS NOT NULL AND handled_at IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE support_tool_audit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    tool VARCHAR(24) CHARACTER SET ascii NOT NULL,
    outcome VARCHAR(16) CHARACTER SET ascii NOT NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_support_tool_time (created_at, tool, outcome),
    CONSTRAINT ck_support_audit_outcome CHECK (outcome IN ('FOUND','NO_RESULT','ERROR'))
) ENGINE=InnoDB;
