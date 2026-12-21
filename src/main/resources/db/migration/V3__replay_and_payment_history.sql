-- Existing requests have no attempt timestamp. Keep that unknown for historical declines.
ALTER TABLE request_log
    ADD COLUMN recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    ADD COLUMN order_id CHAR(36) NULL,
    ADD COLUMN outcome VARCHAR(8) NULL,
    ADD COLUMN cache_until TIMESTAMP(6) NULL,
    ADD INDEX replay_expiry (cache_until),
    ADD FOREIGN KEY (order_id) REFERENCES shop_order(id);

UPDATE request_log
SET order_id = COALESCE(response->>'$.id', response->>'$.order.id'),
    outcome = response->>'$.outcome',
    cache_until = CURRENT_TIMESTAMP(6) + INTERVAL 1 DAY
WHERE response IS NOT NULL;

CREATE TABLE payment_attempt (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id CHAR(36) NOT NULL,
    outcome VARCHAR(8) NOT NULL CHECK (outcome IN ('APPROVED','DECLINED')),
    attempted_at TIMESTAMP(6) NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX attempt_history (order_id, attempted_at),
    FOREIGN KEY (order_id) REFERENCES shop_order(id)
) ENGINE=InnoDB;

-- An approval may have been replayed under multiple keys. Backfill only one per paid order.
INSERT INTO payment_attempt (order_id, outcome, attempted_at)
SELECT id, 'APPROVED', paid_at FROM shop_order WHERE paid_at IS NOT NULL;

INSERT INTO payment_attempt (order_id, outcome, attempted_at)
SELECT order_id, outcome, NULL FROM request_log WHERE outcome='DECLINED';
