-- Existing orders retain their route inventory ownership and have no session or snapshots.
-- Keep uk_order_user_route_active until the session booking cutover.
ALTER TABLE appointment_order
    ADD COLUMN session_id BIGINT NULL,
    ADD COLUMN order_amount DECIMAL(10, 2) NULL,
    ADD COLUMN currency CHAR(3) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN session_starts_at DATETIME(0) NULL,
    ADD COLUMN session_ends_at DATETIME(0) NULL,
    ADD COLUMN route_title_snapshot VARCHAR(100) NULL,
    ADD COLUMN legacy_active_booking_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN session_id IS NULL AND is_deleted = 0 AND order_status IN (0, 1) THEN 1 ELSE NULL END
    ) VIRTUAL,
    ADD COLUMN session_pet_active_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN session_id IS NOT NULL AND is_deleted = 0 AND order_status IN (0, 1, 3) THEN 1 ELSE NULL END
    ) VIRTUAL,
    ADD UNIQUE KEY uk_order_legacy_route_active (user_id, route_id, legacy_active_booking_key),
    ADD UNIQUE KEY uk_order_session_pet_active (session_id, pet_id, session_pet_active_key),
    ADD KEY idx_order_session_route_status (session_id, route_id, order_status, id),
    ADD KEY idx_order_pet_session_conflict (pet_id, is_deleted, order_status, session_id),
    ADD CONSTRAINT fk_order_session_route FOREIGN KEY (session_id, route_id) REFERENCES route_session (id, route_id),
    ADD CONSTRAINT chk_order_session_amount CHECK (order_amount >= 0),
    ADD CONSTRAINT chk_order_session_currency CHECK (currency = 'CNY');
