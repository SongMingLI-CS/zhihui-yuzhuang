-- Unresolved legacy deadlines stay NULL until a reviewed, separate reconciliation.
-- Stop on duplicate receipts. Never select a winner or rewrite payment history.
ALTER TABLE t_order
    ADD COLUMN payment_expires_at_ms BIGINT CHECK (payment_expires_at_ms > 0),
    ADD COLUMN close_failure_count INTEGER NOT NULL DEFAULT 0 CHECK (close_failure_count BETWEEN 0 AND 3),
    ADD COLUMN close_retry_after_ms BIGINT NOT NULL DEFAULT 0 CHECK (close_retry_after_ms >= 0);

CREATE UNIQUE INDEX uk_order_channel_receipt
    ON t_order (tenant_id, pay_channel, pay_trade_no)
    WHERE pay_channel IS NOT NULL AND pay_trade_no IS NOT NULL;
CREATE INDEX idx_order_close_due
    ON t_order (payment_expires_at_ms, id)
    WHERE status = 'STOCK_CONFIRMED' AND fulfillment_status = 'PENDING'
      AND paid_at IS NULL AND pay_channel IS NULL AND pay_trade_no IS NULL
      AND close_failure_count < 3 AND payment_expires_at_ms IS NOT NULL;
