CREATE TABLE ai_agent_task (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    user_id BIGINT NOT NULL,
    conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    request_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    goal VARCHAR(1200) NOT NULL,
    revision INT NOT NULL,
    state VARCHAR(24) CHARACTER SET ascii NOT NULL,
    requirements JSON,
    message VARCHAR(500),
    run_until DATETIME(6),
    expires_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_ai_agent_request (user_id, request_key),
    KEY idx_ai_agent_conversation (conversation_id, created_at),
    CONSTRAINT fk_ai_agent_user FOREIGN KEY (user_id) REFERENCES sys_user (id),
    CONSTRAINT fk_ai_agent_conversation FOREIGN KEY (conversation_id)
        REFERENCES ai_assistant_conversation (id) ON DELETE SET NULL,
    CONSTRAINT ck_ai_agent_task_state CHECK (state IN
        ('PLANNING','NEEDS_INPUT','AWAITING_CONFIRMATION','CONFIRMING','BOOKED','FAILED','CANCELLED','EXPIRED')),
    CONSTRAINT ck_ai_agent_run_lease CHECK ((state = 'PLANNING') = (run_until IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE ai_agent_step (
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision INT NOT NULL,
    ordinal INT NOT NULL,
    tool VARCHAR(40) CHARACTER SET ascii NOT NULL,
    outcome VARCHAR(16) CHARACTER SET ascii NOT NULL,
    summary VARCHAR(180) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (task_id, revision, ordinal),
    UNIQUE KEY uk_ai_agent_step_tool (task_id, revision, tool),
    CONSTRAINT fk_ai_agent_step_task FOREIGN KEY (task_id) REFERENCES ai_agent_task (id)
) ENGINE=InnoDB;

CREATE TABLE ai_agent_proposal (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision INT NOT NULL,
    pet_id BIGINT NOT NULL,
    route_id BIGINT NOT NULL,
    session_id BIGINT NOT NULL,
    amount DECIMAL(10,2) NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii NOT NULL,
    snapshot JSON NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    confirm_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    order_id BIGINT,
    confirm_until DATETIME(6),
    UNIQUE KEY uk_ai_agent_proposal_revision (task_id, revision),
    UNIQUE KEY uk_ai_agent_proposal_order (order_id),
    CONSTRAINT fk_ai_agent_proposal_task FOREIGN KEY (task_id) REFERENCES ai_agent_task (id),
    CONSTRAINT ck_ai_agent_proposal_state CHECK (state IN ('OFFERED','CLAIMED','BOOKED','REVOKED','EXPIRED','STALE')),
    CONSTRAINT ck_ai_agent_proposal_amount CHECK (amount >= 0),
    CONSTRAINT ck_ai_agent_proposal_claim CHECK (
        (confirm_key IS NULL AND order_id IS NULL AND confirm_until IS NULL)
        OR (confirm_key IS NOT NULL AND order_id IS NOT NULL AND confirm_until IS NOT NULL))
) ENGINE=InnoDB;
