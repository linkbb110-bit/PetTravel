ALTER TABLE IF EXISTS appointment_order DROP CONSTRAINT IF EXISTS fk_order_applied_payment;
DROP TABLE IF EXISTS trade_action_audit;
DROP TABLE IF EXISTS trade_exception;
DROP TABLE IF EXISTS trade_operation;
DROP TABLE IF EXISTS trade_fact_inbox;
DROP TABLE IF EXISTS refund_order;
DROP TABLE IF EXISTS payment_attempt;
DROP TABLE IF EXISTS inventory_compensation_task;
DROP TABLE IF EXISTS appointment_order;
DROP TABLE IF EXISTS route_session;
DROP TABLE IF EXISTS pet_info;
DROP TABLE IF EXISTS camp_route;
DROP TABLE IF EXISTS sys_user;

CREATE TABLE camp_route (
    id BIGINT PRIMARY KEY,
    title VARCHAR(100) NOT NULL,
    price DECIMAL(10, 2) NOT NULL,
    total_stock INT NOT NULL,
    available_stock INT NOT NULL,
    version INT NOT NULL DEFAULT 0,
    status INT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted INT NOT NULL DEFAULT 0,
    CHECK (available_stock >= 0),
    CHECK (available_stock <= total_stock)
);

CREATE TABLE route_session (
    id BIGINT PRIMARY KEY,
    route_id BIGINT NOT NULL,
    starts_at TIMESTAMP(0) NOT NULL,
    ends_at TIMESTAMP(0) NOT NULL,
    booking_deadline_at TIMESTAMP(0) NOT NULL,
    price DECIMAL(10, 2) NOT NULL,
    total_stock INT NOT NULL,
    available_stock INT NOT NULL,
    status TINYINT NOT NULL DEFAULT 0,
    inventory_ready TINYINT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    create_time TIMESTAMP(0) NOT NULL,
    update_time TIMESTAMP(0) NOT NULL,
    CONSTRAINT uk_session_id_route UNIQUE(id, route_id),
    CONSTRAINT fk_session_route FOREIGN KEY (route_id) REFERENCES camp_route (id),
    CHECK (booking_deadline_at <= starts_at AND starts_at < ends_at),
    CHECK (price >= 0),
    CHECK (available_stock >= 0 AND available_stock <= total_stock),
    CHECK (status IN (0, 1, 2, 3, 4)),
    CHECK (inventory_ready IN (0, 1))
);
CREATE INDEX idx_session_route_status_start ON route_session(route_id, status, starts_at, id);
CREATE INDEX idx_session_status_end ON route_session(status, ends_at, id);

CREATE TABLE pet_info (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    name VARCHAR(50) NOT NULL,
    breed VARCHAR(50) NOT NULL,
    age INT NOT NULL,
    avatar_url VARCHAR(500),
    vaccine_status INT NOT NULL,
    character_tags VARCHAR(1000),
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted INT NOT NULL DEFAULT 0
);

CREATE TABLE appointment_order (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    pet_id BIGINT NOT NULL,
    route_id BIGINT NOT NULL,
    order_status INT NOT NULL,
    pay_time TIMESTAMP,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted INT NOT NULL DEFAULT 0,
    session_id BIGINT,
    order_amount DECIMAL(10, 2),
    currency CHAR(3),
    session_starts_at TIMESTAMP(0),
    session_ends_at TIMESTAMP(0),
    route_title_snapshot VARCHAR(100),
    active_booking_key INT GENERATED ALWAYS AS (
        CASE WHEN order_status IN (0, 1) AND is_deleted = 0 THEN 1 ELSE NULL END
    ),
    legacy_active_booking_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN session_id IS NULL AND is_deleted = 0 AND order_status IN (0, 1) THEN 1 ELSE NULL END
    ),
    session_pet_active_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN session_id IS NOT NULL AND is_deleted = 0 AND order_status IN (0, 1, 3) THEN 1 ELSE NULL END
    ),
    CONSTRAINT uk_order_user_route_active UNIQUE(user_id, route_id, active_booking_key),
    CONSTRAINT uk_order_legacy_route_active UNIQUE(user_id, route_id, legacy_active_booking_key),
    CONSTRAINT uk_order_session_pet_active UNIQUE(session_id, pet_id, session_pet_active_key),
    CONSTRAINT fk_order_session_route FOREIGN KEY (session_id, route_id) REFERENCES route_session (id, route_id),
    CHECK (order_amount >= 0),
    CHECK (currency = 'CNY')
);
CREATE INDEX idx_order_active ON appointment_order(user_id, route_id, order_status, is_deleted);
CREATE INDEX idx_order_timeout ON appointment_order(order_status, is_deleted, create_time);
CREATE INDEX idx_order_session_route_status ON appointment_order(session_id, route_id, order_status, id);
CREATE INDEX idx_order_pet_session_conflict ON appointment_order(pet_id, is_deleted, order_status, session_id);

CREATE TABLE inventory_compensation_task (
    id BIGINT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    route_id BIGINT NOT NULL,
    session_id BIGINT,
    task_type VARCHAR(32) NOT NULL,
    task_status VARCHAR(16) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_time TIMESTAMP NOT NULL,
    last_error VARCHAR(500),
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_inventory_task_order_type UNIQUE(order_id, task_type)
);

CREATE INDEX idx_inventory_task_session_retry ON inventory_compensation_task(session_id, task_status, next_retry_time);
CREATE INDEX idx_inventory_task_route_session_status ON inventory_compensation_task(route_id, session_id, task_status);

CREATE TABLE sys_user (
    id BIGINT PRIMARY KEY,
    username VARCHAR(50) NOT NULL UNIQUE,
    password VARCHAR(100) NOT NULL,
    phone VARCHAR(20),
    role_type INT NOT NULL,
    status INT NOT NULL,
    auth_version BIGINT NOT NULL DEFAULT 0,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted INT NOT NULL DEFAULT 0
);

-- 旧订单保留空策略及空截止，新增订单保存创建时确定的支付条件。
ALTER TABLE appointment_order
    ADD COLUMN payment_deadline_at_utc TIMESTAMP(0) NULL;
ALTER TABLE appointment_order
    ADD COLUMN payment_policy VARCHAR(16) NULL;
ALTER TABLE appointment_order
    ADD COLUMN close_reason VARCHAR(32) NULL;
ALTER TABLE appointment_order
    ADD COLUMN applied_payment_id BIGINT NULL;
ALTER TABLE appointment_order
    ADD CONSTRAINT chk_order_payment_policy CHECK (
        (payment_policy IS NULL AND payment_deadline_at_utc IS NULL)
        OR (
            payment_policy IS NOT NULL
            AND payment_deadline_at_utc IS NOT NULL
            AND order_amount IS NOT NULL
            AND currency IS NOT NULL
            AND (
                (payment_policy = 'FREE' AND order_amount = 0)
                OR (payment_policy IN ('DEMO', 'GATEWAY') AND order_amount > 0)
            )
        )
    );
ALTER TABLE appointment_order
    ADD CONSTRAINT chk_order_payment_before_departure CHECK (
        payment_deadline_at_utc IS NULL
        OR session_starts_at IS NULL
        OR payment_deadline_at_utc <= session_starts_at
    );
CREATE INDEX idx_order_payment_deadline ON appointment_order(order_status, is_deleted, payment_deadline_at_utc, id);

-- 交易金额以分存储，交易时间按 UTC 秒存储。
CREATE TABLE payment_attempt (
    id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    merchant_payment_no VARCHAR(64) NOT NULL,
    provider_payment_no VARCHAR(128) NULL,
    provider_account VARCHAR(64) NULL,
    channel VARCHAR(24) NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency CHAR(3) NOT NULL,
    status VARCHAR(24) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    provider_paid_at_utc TIMESTAMP(0) NULL,
    create_time_utc TIMESTAMP(0) NOT NULL,
    update_time_utc TIMESTAMP(0) NOT NULL,
    active_attempt_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN status IN ('CREATE_PENDING', 'OPEN', 'UNKNOWN') THEN 1 ELSE NULL END
    ),
    PRIMARY KEY (id),
    CONSTRAINT uk_payment_merchant_no UNIQUE (merchant_payment_no),
    CONSTRAINT uk_payment_provider_no UNIQUE (channel, provider_account, provider_payment_no),
    CONSTRAINT uk_payment_request_key UNIQUE (order_id, user_id, idempotency_key),
    CONSTRAINT uk_payment_active_attempt UNIQUE (order_id, active_attempt_key),
    CONSTRAINT uk_payment_order_pair UNIQUE (id, order_id),
    CONSTRAINT uk_payment_refund_basis UNIQUE (id, order_id, channel, provider_account, amount_minor, currency),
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
);
CREATE INDEX idx_payment_order_history ON payment_attempt(order_id, id);
CREATE INDEX idx_payment_status ON payment_attempt(status, update_time_utc, id);

ALTER TABLE appointment_order
    ADD CONSTRAINT fk_order_applied_payment
        FOREIGN KEY (applied_payment_id, id) REFERENCES payment_attempt (id, order_id);

CREATE TABLE refund_order (
    id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    payment_id BIGINT NOT NULL,
    merchant_refund_no VARCHAR(64) NOT NULL,
    provider_refund_no VARCHAR(128) NULL,
    provider_account VARCHAR(64) NOT NULL,
    channel VARCHAR(24) NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency CHAR(3) NOT NULL,
    status VARCHAR(24) NOT NULL,
    purpose VARCHAR(24) NOT NULL DEFAULT 'ORDER_CANCELLATION',
    requested_by BIGINT NULL,
    reviewed_by BIGINT NULL,
    reason_code VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    reviewed_at_utc TIMESTAMP(0) NULL,
    provider_refunded_at_utc TIMESTAMP(0) NULL,
    create_time_utc TIMESTAMP(0) NOT NULL,
    update_time_utc TIMESTAMP(0) NOT NULL,
    active_refund_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN status IN ('REQUESTED', 'APPROVED', 'SUBMITTED', 'UNKNOWN', 'SUCCEEDED')
            THEN 1 ELSE NULL END
    ),
    PRIMARY KEY (id),
    CONSTRAINT uk_refund_merchant_no UNIQUE (merchant_refund_no),
    CONSTRAINT uk_refund_provider_no UNIQUE (channel, provider_account, provider_refund_no),
    CONSTRAINT uk_refund_request_key UNIQUE (payment_id, idempotency_key),
    CONSTRAINT uk_refund_active_payment UNIQUE (payment_id, active_refund_key),
    CONSTRAINT uk_refund_order_pair UNIQUE (id, order_id),
    CONSTRAINT fk_refund_original_payment
        FOREIGN KEY (payment_id, order_id, channel, provider_account, amount_minor, currency)
        REFERENCES payment_attempt (id, order_id, channel, provider_account, amount_minor, currency),
    CONSTRAINT chk_refund_status CHECK (
        status IN ('REQUESTED', 'REJECTED', 'APPROVED', 'SUBMITTED', 'UNKNOWN', 'SUCCEEDED', 'FAILED')
    ),
    CONSTRAINT chk_refund_amount CHECK (amount_minor > 0),
    CONSTRAINT chk_refund_purpose CHECK (purpose IN ('ORDER_CANCELLATION', 'EXCEPTION_REFUND'))
);
CREATE INDEX idx_refund_order_history ON refund_order(order_id, id);
CREATE INDEX idx_refund_status ON refund_order(status, update_time_utc, id);

ALTER TABLE refund_order ADD COLUMN unfrozen_at_utc TIMESTAMP(0) NULL;
ALTER TABLE refund_order ADD CONSTRAINT chk_refund_unfreeze_status
    CHECK (unfrozen_at_utc IS NULL OR status = 'FAILED');

CREATE TABLE trade_action_audit (
    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    object_id BIGINT NOT NULL,
    action_code VARCHAR(48) NOT NULL,
    reason_code VARCHAR(64) NOT NULL,
    occurred_at_utc TIMESTAMP(0) NOT NULL
);
CREATE INDEX idx_trade_audit_order ON trade_action_audit(order_id, id);

CREATE TABLE trade_operation (
    id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    payment_id BIGINT NULL,
    refund_id BIGINT NULL,
    operation_type VARCHAR(32) NOT NULL,
    operation_key VARCHAR(128) NOT NULL,
    generation INT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    next_attempt_at_utc TIMESTAMP(0) NOT NULL,
    lease_until_utc TIMESTAMP(0) NULL,
    claim_version BIGINT NOT NULL DEFAULT 0,
    may_have_been_sent TINYINT NOT NULL DEFAULT 0,
    last_error_code VARCHAR(64) NULL,
    create_time_utc TIMESTAMP(0) NOT NULL,
    update_time_utc TIMESTAMP(0) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_trade_operation_generation UNIQUE (operation_key, generation),
    CONSTRAINT fk_trade_operation_order FOREIGN KEY (order_id) REFERENCES appointment_order (id),
    CONSTRAINT fk_trade_operation_payment FOREIGN KEY (payment_id, order_id) REFERENCES payment_attempt (id, order_id),
    CONSTRAINT fk_trade_operation_refund FOREIGN KEY (refund_id, order_id) REFERENCES refund_order (id, order_id),
    CONSTRAINT chk_trade_operation_status CHECK (status IN ('PENDING', 'PROCESSING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT chk_trade_operation_retries CHECK (generation >= 0 AND retry_count >= 0 AND claim_version >= 0),
    CONSTRAINT chk_trade_operation_sent CHECK (may_have_been_sent IN (0, 1))
);
CREATE INDEX idx_trade_operation_due ON trade_operation(status, next_attempt_at_utc, id);
CREATE INDEX idx_trade_operation_lease ON trade_operation(status, lease_until_utc, id);
CREATE INDEX idx_trade_operation_order ON trade_operation(order_id, operation_type, id);

-- 外部事实允许暂时未匹配本地订单，避免查单或回调证据因外键拒绝而丢失。
CREATE TABLE trade_fact_inbox (
    id BIGINT NOT NULL,
    channel VARCHAR(24) NOT NULL,
    provider_account VARCHAR(64) NOT NULL,
    source VARCHAR(24) NOT NULL,
    fact_key VARCHAR(128) NOT NULL,
    digest CHAR(64) NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    event_status VARCHAR(32) NOT NULL,
    order_id BIGINT NULL,
    merchant_payment_no VARCHAR(64) NULL,
    provider_payment_no VARCHAR(128) NULL,
    merchant_refund_no VARCHAR(64) NULL,
    provider_refund_no VARCHAR(128) NULL,
    amount_minor BIGINT NULL,
    currency CHAR(3) NULL,
    occurred_at_utc TIMESTAMP(0) NULL,
    received_at_utc TIMESTAMP(0) NOT NULL,
    status VARCHAR(16) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    next_attempt_at_utc TIMESTAMP(0) NOT NULL,
    lease_until_utc TIMESTAMP(0) NULL,
    claim_version BIGINT NOT NULL DEFAULT 0,
    last_error_code VARCHAR(64) NULL,
    update_time_utc TIMESTAMP(0) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_trade_fact_identity UNIQUE (channel, provider_account, source, fact_key),
    CONSTRAINT chk_trade_fact_status CHECK (status IN ('PENDING', 'PROCESSING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT chk_trade_fact_retries CHECK (retry_count >= 0 AND claim_version >= 0)
);
CREATE INDEX idx_trade_fact_due ON trade_fact_inbox(status, next_attempt_at_utc, id);
CREATE INDEX idx_trade_fact_lease ON trade_fact_inbox(status, lease_until_utc, id);
CREATE INDEX idx_trade_fact_payment ON trade_fact_inbox(channel, provider_account, merchant_payment_no, id);
CREATE INDEX idx_trade_fact_refund ON trade_fact_inbox(channel, provider_account, merchant_refund_no, id);

CREATE TABLE trade_exception (
    id BIGINT NOT NULL,
    order_id BIGINT NULL,
    payment_id BIGINT NULL,
    refund_id BIGINT NULL,
    fact_id BIGINT NULL,
    exception_type VARCHAR(64) NOT NULL,
    dedupe_key VARCHAR(160) NOT NULL,
    previous_status VARCHAR(24) NULL,
    status VARCHAR(16) NOT NULL,
    next_check_at_utc TIMESTAMP(0) NULL,
    handled_by BIGINT NULL,
    detail VARCHAR(500) NULL,
    create_time_utc TIMESTAMP(0) NOT NULL,
    update_time_utc TIMESTAMP(0) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_trade_exception_dedupe UNIQUE (exception_type, dedupe_key),
    CONSTRAINT fk_trade_exception_order FOREIGN KEY (order_id) REFERENCES appointment_order (id),
    CONSTRAINT fk_trade_exception_payment FOREIGN KEY (payment_id) REFERENCES payment_attempt (id),
    CONSTRAINT fk_trade_exception_refund FOREIGN KEY (refund_id) REFERENCES refund_order (id),
    CONSTRAINT fk_trade_exception_fact FOREIGN KEY (fact_id) REFERENCES trade_fact_inbox (id),
    CONSTRAINT chk_trade_exception_status CHECK (status IN ('OPEN', 'RESOLVED', 'MANUAL_REVIEW'))
);
CREATE INDEX idx_trade_exception_order ON trade_exception(order_id, status, id);
CREATE INDEX idx_trade_exception_review ON trade_exception(status, next_check_at_utc, id);
