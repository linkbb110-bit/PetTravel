-- 失败退款继续冻结履约，直到管理员根据可信终态作出有审计的解冻决定。
ALTER TABLE refund_order
    ADD COLUMN unfrozen_at_utc DATETIME(0) NULL,
    ADD CONSTRAINT chk_refund_unfreeze_status CHECK (unfrozen_at_utc IS NULL OR status = 'FAILED');

CREATE TABLE trade_action_audit (
    id BIGINT NOT NULL AUTO_INCREMENT,
    actor_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    object_id BIGINT NOT NULL,
    action_code VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reason_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at_utc DATETIME(0) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_trade_audit_order (order_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
