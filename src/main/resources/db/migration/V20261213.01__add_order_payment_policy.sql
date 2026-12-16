-- 旧订单保留空策略及空截止，新增订单保存创建时确定的支付条件。
ALTER TABLE appointment_order
    ADD COLUMN payment_deadline_at_utc DATETIME(0) NULL,
    ADD COLUMN payment_policy VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN close_reason VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN applied_payment_id BIGINT NULL,
    ADD KEY idx_order_payment_deadline (order_status, is_deleted, payment_deadline_at_utc, id),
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
    ),
    ADD CONSTRAINT chk_order_payment_before_departure CHECK (
        payment_deadline_at_utc IS NULL
        OR session_starts_at IS NULL
        OR payment_deadline_at_utc <= session_starts_at
    );
