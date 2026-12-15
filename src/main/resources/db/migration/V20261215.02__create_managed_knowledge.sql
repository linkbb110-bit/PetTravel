CREATE TABLE kb_book (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    visibility ENUM('PUBLIC', 'ADMIN') NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE kb_document (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    book_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(150) NOT NULL,
    visibility ENUM('PUBLIC', 'ADMIN') NOT NULL,
    state ENUM('DRAFT', 'PUBLISHED', 'HIDDEN', 'DELETED') NOT NULL,
    active_version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY idx_kb_doc_book (book_id, state),
    CONSTRAINT fk_kb_doc_book FOREIGN KEY (book_id) REFERENCES kb_book(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE kb_version (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    document_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision INT NOT NULL,
    filename VARCHAR(150) NOT NULL,
    format ENUM('TXT', 'MD', 'DOCX', 'PDF') NOT NULL,
    byte_size INT NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source VARCHAR(160) NOT NULL,
    source_url VARCHAR(400) NOT NULL,
    body MEDIUMTEXT,
    ready_generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_kb_version_revision (document_id, revision),
    KEY idx_kb_version_hash (content_hash),
    CONSTRAINT fk_kb_version_doc FOREIGN KEY (document_id) REFERENCES kb_document(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE kb_chunk (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ordinal INT NOT NULL,
    body VARCHAR(1000) NOT NULL,
    UNIQUE KEY uk_kb_chunk_position (version_id, ordinal),
    CONSTRAINT fk_kb_chunk_version FOREIGN KEY (version_id) REFERENCES kb_version(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE kb_job (
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    state ENUM('PENDING', 'RUNNING', 'READY', 'FAILED', 'CANCELLED') NOT NULL,
    generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    attempts INT NOT NULL DEFAULT 0,
    processed INT NOT NULL DEFAULT 0,
    total INT NOT NULL DEFAULT 0,
    available_at DATETIME(6) NOT NULL,
    lease_until DATETIME(6),
    error_code VARCHAR(40),
    updated_at DATETIME(6) NOT NULL,
    KEY idx_kb_job_due (state, available_at, lease_until),
    CONSTRAINT fk_kb_job_version FOREIGN KEY (version_id) REFERENCES kb_version(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE kb_generation (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    embedding_identity VARCHAR(300) NOT NULL,
    dimensions INT NOT NULL,
    chunk_version VARCHAR(40) NOT NULL,
    state ENUM('BUILDING', 'READY', 'RETIRED', 'CLEANED') NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY idx_kb_generation_gc (state, updated_at),
    CONSTRAINT fk_kb_generation_version FOREIGN KEY (version_id) REFERENCES kb_version(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE kb_audit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    action VARCHAR(40) NOT NULL,
    target_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_kb_audit_target (target_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
