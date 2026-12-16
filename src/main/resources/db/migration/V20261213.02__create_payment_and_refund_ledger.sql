-- 交易金额以分存储，交易时间按 UTC 秒存储。
CREATE TABLE payment_attempt (
    id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    merchant_payment_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    provider_payment_no VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    provider_account VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    channel VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency CHAR(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    idempotency_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    provider_paid_at_utc DATETIME(0) NULL,
    create_time_utc DATETIME(0) NOT NULL,
    update_time_utc DATETIME(0) NOT NULL,
    active_attempt_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN status IN ('CREATE_PENDING', 'OPEN', 'UNKNOWN') THEN 1 ELSE NULL END
    ) VIRTUAL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_payment_merchant_no (merchant_payment_no),
    UNIQUE KEY uk_payment_provider_no (channel, provider_account, provider_payment_no),
    UNIQUE KEY uk_payment_request_key (order_id, user_id, idempotency_key),
    UNIQUE KEY uk_payment_active_attempt (order_id, active_attempt_key),
    UNIQUE KEY uk_payment_order_pair (id, order_id),
    UNIQUE KEY uk_payment_refund_basis (id, order_id, channel, provider_account, amount_minor, currency),
    KEY idx_payment_order_history (order_id, id),
    KEY idx_payment_status (status, update_time_utc, id),
    CONSTRAINT fk_payment_order FOREIGN KEY (order_id) REFERENCES appointment_order (id),
    CONSTRAINT chk_payment_status CHECK (
        status IN ('CREATE_PENDING', 'OPEN', 'UNKNOWN', 'CLOSED', 'FAILED', 'SUCCEEDED')
    ),
    CONSTRAINT chk_payment_amount_source CHECK (
        (channel = 'FREE' AND amount_minor = 0 AND provider_account IS NULL
            AND provider_payment_no IS NULL AND provider_paid_at_utc IS NULL)
        OR (channel <> 'FREE' AND amount_minor > 0 AND provider_account IS NOT NULL)
    ),
    CONSTRAINT chk_payment_currency CHECK (currency = 'CNY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE appointment_order
    ADD CONSTRAINT fk_order_applied_payment
        FOREIGN KEY (applied_payment_id, id) REFERENCES payment_attempt (id, order_id);

CREATE TABLE refund_order (
    id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    payment_id BIGINT NOT NULL,
    merchant_refund_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    provider_refund_no VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    provider_account VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    channel VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency CHAR(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    purpose VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'ORDER_CANCELLATION',
    requested_by BIGINT NULL,
    reviewed_by BIGINT NULL,
    reason_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    idempotency_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reviewed_at_utc DATETIME(0) NULL,
    provider_refunded_at_utc DATETIME(0) NULL,
    create_time_utc DATETIME(0) NOT NULL,
    update_time_utc DATETIME(0) NOT NULL,
    active_refund_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN status IN ('REQUESTED', 'APPROVED', 'SUBMITTED', 'UNKNOWN', 'SUCCEEDED')
            THEN 1 ELSE NULL END
    ) VIRTUAL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_merchant_no (merchant_refund_no),
    UNIQUE KEY uk_refund_provider_no (channel, provider_account, provider_refund_no),
    UNIQUE KEY uk_refund_request_key (payment_id, idempotency_key),
    UNIQUE KEY uk_refund_active_payment (payment_id, active_refund_key),
    UNIQUE KEY uk_refund_order_pair (id, order_id),
    KEY idx_refund_order_history (order_id, id),
    KEY idx_refund_status (status, update_time_utc, id),
    CONSTRAINT fk_refund_original_payment
        FOREIGN KEY (payment_id, order_id, channel, provider_account, amount_minor, currency)
        REFERENCES payment_attempt (id, order_id, channel, provider_account, amount_minor, currency),
    CONSTRAINT chk_refund_status CHECK (
        status IN ('REQUESTED', 'REJECTED', 'APPROVED', 'SUBMITTED', 'UNKNOWN', 'SUCCEEDED', 'FAILED')
    ),
    CONSTRAINT chk_refund_amount CHECK (amount_minor > 0),
    CONSTRAINT chk_refund_purpose CHECK (purpose IN ('ORDER_CANCELLATION', 'EXCEPTION_REFUND'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
