CREATE TABLE ai_assistant_conversation (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    user_id BIGINT NOT NULL,
    title VARCHAR(80) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY idx_ai_conversation_owner (user_id, updated_at, id),
    CONSTRAINT fk_ai_conversation_owner FOREIGN KEY (user_id) REFERENCES sys_user (id)
) ENGINE=InnoDB;

CREATE TABLE ai_assistant_message (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    speaker VARCHAR(9) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content TEXT NOT NULL,
    details JSON,
    error_code VARCHAR(32) CHARACTER SET ascii,
    lease_expires_at DATETIME(6),
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_ai_message_request (conversation_id, request_key, speaker),
    KEY idx_ai_message_cursor (conversation_id, id),
    KEY idx_ai_message_active (conversation_id, status, lease_expires_at),
    CONSTRAINT fk_ai_message_conversation FOREIGN KEY (conversation_id)
        REFERENCES ai_assistant_conversation (id) ON DELETE CASCADE,
    CONSTRAINT ck_ai_message_speaker CHECK (speaker IN ('USER', 'ASSISTANT')),
    CONSTRAINT ck_ai_message_status CHECK (status IN ('GENERATING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    CONSTRAINT ck_ai_message_lease CHECK ((status = 'GENERATING') = (lease_expires_at IS NOT NULL))
) ENGINE=InnoDB;
