-- V75: consolidated remediation for the 2026-12-18 deep analysis.
-- Additive/safe on fresh installs and existing databases.

-- ── Auth / sessions / MFA ────────────────────────────────────────────────────
ALTER TABLE "user" ADD COLUMN IF NOT EXISTS mfa_recovery_codes TEXT;

ALTER TABLE refresh_token ADD COLUMN IF NOT EXISTS family_id VARCHAR(50);
ALTER TABLE refresh_token ADD COLUMN IF NOT EXISTS revoked_reason VARCHAR(30);
UPDATE refresh_token SET family_id = id WHERE family_id IS NULL;
CREATE INDEX IF NOT EXISTS refresh_token_family_id_idx ON refresh_token(family_id);

ALTER TABLE blacklisted_token ADD COLUMN IF NOT EXISTS expires_at TIMESTAMP;
UPDATE blacklisted_token
SET expires_at = blacklisted_at + INTERVAL '15 minutes'
WHERE expires_at IS NULL;
CREATE INDEX IF NOT EXISTS blacklisted_token_expires_at_idx ON blacklisted_token(expires_at);

-- ── Orders: snapshots, idempotency fingerprint, POS idempotency ──────────────
ALTER TABLE "order" ADD COLUMN IF NOT EXISTS idempotency_hash VARCHAR(64);
ALTER TABLE "order" ADD COLUMN IF NOT EXISTS shipping_tax_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00;
ALTER TABLE "order" ADD COLUMN IF NOT EXISTS coupon_id VARCHAR(50) REFERENCES coupon(id) ON DELETE SET NULL;
ALTER TABLE "order" ADD COLUMN IF NOT EXISTS coupon_discount_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00;
ALTER TABLE "order" ADD COLUMN IF NOT EXISTS promotion_id VARCHAR(50) REFERENCES promotion(id) ON DELETE SET NULL;
ALTER TABLE "order" ADD COLUMN IF NOT EXISTS promotion_discount_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00;
ALTER TABLE "order" ADD COLUMN IF NOT EXISTS shipping_method_id VARCHAR(50) REFERENCES shipping_method(id) ON DELETE SET NULL;
ALTER TABLE "order" ADD COLUMN IF NOT EXISTS shipping_method_price DECIMAL(10,2);
CREATE INDEX IF NOT EXISTS order_shipping_method_id_idx ON "order"(shipping_method_id);

CREATE UNIQUE INDEX IF NOT EXISTS order_user_idempotency_unique
  ON "order"(user_id, idempotency_key)
  WHERE idempotency_key IS NOT NULL;

-- Deduplicate legacy POS retry keys before enforcing per-shop scope.
UPDATE "order" o
SET idempotency_key = NULL
WHERE o.fulfillment_type = 'POS'
  AND o.idempotency_key IS NOT NULL
  AND EXISTS (
      SELECT 1
      FROM "order" newer
      WHERE newer.fulfillment_type = 'POS'
        AND newer.shop_id = o.shop_id
        AND newer.idempotency_key = o.idempotency_key
        AND (newer.created_at, newer.id) > (o.created_at, o.id)
  );
CREATE UNIQUE INDEX IF NOT EXISTS order_pos_shop_idempotency_unique
  ON "order"(shop_id, idempotency_key)
  WHERE fulfillment_type = 'POS' AND idempotency_key IS NOT NULL;

-- ── Money/contact schema drift ───────────────────────────────────────────────
ALTER TABLE order_item ALTER COLUMN price TYPE DECIMAL(12,2);
ALTER TABLE order_item ALTER COLUMN discount_amount TYPE DECIMAL(12,2);
ALTER TABLE order_item ALTER COLUMN tax_amount TYPE DECIMAL(12,2);
ALTER TABLE order_item ALTER COLUMN total TYPE DECIMAL(12,2);

ALTER TABLE shipping_address ALTER COLUMN email TYPE VARCHAR(255);
ALTER TABLE shipping_address ALTER COLUMN phone_number TYPE VARCHAR(50);

ALTER TABLE payment ALTER COLUMN amount TYPE DECIMAL(12,2);
ALTER TABLE refund_request ALTER COLUMN refund_amount TYPE DECIMAL(12,2);
ALTER TABLE refund_request ALTER COLUMN shipping_refund TYPE DECIMAL(12,2);
ALTER TABLE refund_request ALTER COLUMN tax_refund TYPE DECIMAL(12,2);
ALTER TABLE refund_request ALTER COLUMN provider_refund_status TYPE VARCHAR(50);
ALTER TABLE chargeback ALTER COLUMN amount TYPE DECIMAL(12,2);

-- Keep one link per provider refund id before enforcing uniqueness.
UPDATE refund_request r
SET provider_refund_id = NULL
WHERE r.provider_refund_id IS NOT NULL
  AND EXISTS (
      SELECT 1
      FROM refund_request newer
      WHERE newer.provider_refund_id = r.provider_refund_id
        AND (newer.created_at, newer.id) > (r.created_at, r.id)
  );
CREATE UNIQUE INDEX IF NOT EXISTS refund_request_provider_refund_id_unique
  ON refund_request(provider_refund_id)
  WHERE provider_refund_id IS NOT NULL;

-- ── Shipping methods lifecycle + FX rate history ─────────────────────────────
ALTER TABLE shipping_method ADD COLUMN IF NOT EXISTS is_active BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE shipping_method ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMP;
CREATE INDEX IF NOT EXISTS shipping_method_is_active_idx ON shipping_method(is_active);
CREATE INDEX IF NOT EXISTS shipping_method_deleted_at_idx ON shipping_method(deleted_at);

CREATE TABLE IF NOT EXISTS fx_rate_history (
    id              VARCHAR(50) PRIMARY KEY,
    created_at      TIMESTAMP NOT NULL DEFAULT (NOW() AT TIME ZONE 'utc'),
    updated_at      TIMESTAMP,
    base_currency   VARCHAR(3) NOT NULL DEFAULT 'USD',
    target_currency VARCHAR(3) NOT NULL,
    rate            DECIMAL(18,6) NOT NULL,
    effective_at    TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS fx_rate_history_target_currency_idx ON fx_rate_history(target_currency);

-- ── Catalog search / review indexes ──────────────────────────────────────────
CREATE INDEX IF NOT EXISTS product_brand_id_idx ON product(brand_id);
CREATE INDEX IF NOT EXISTS product_sub_category_id_idx ON product(sub_category_id);
CREATE INDEX IF NOT EXISTS product_created_at_idx ON product(created_at);
CREATE INDEX IF NOT EXISTS shop_category_id_idx ON shop(category_id);
CREATE INDEX IF NOT EXISTS inventory_product_variant_warehouse_idx
  ON inventory(product_id, variant_id, warehouse_id);
CREATE INDEX IF NOT EXISTS review_rating_product_status_idx
  ON review_rating(product_id, status);
CREATE INDEX IF NOT EXISTS review_rating_product_status_rating_idx
  ON review_rating(product_id, status, rating);
CREATE INDEX IF NOT EXISTS product_translation_name_trgm_idx
  ON product_translation USING GIN (name gin_trgm_ops);
CREATE INDEX IF NOT EXISTS product_translation_description_trgm_idx
  ON product_translation USING GIN (description gin_trgm_ops);

-- ── Inventory movement ledger + shipment/POS uniqueness + FK hardening ───────
CREATE TABLE IF NOT EXISTS inventory_movement (
    id              VARCHAR(50) PRIMARY KEY,
    created_at      TIMESTAMP NOT NULL DEFAULT (NOW() AT TIME ZONE 'utc'),
    updated_at      TIMESTAMP,
    product_id      VARCHAR(50) NOT NULL REFERENCES product(id) ON DELETE CASCADE,
    variant_id      VARCHAR(50) REFERENCES product_variant(id) ON DELETE SET NULL,
    shop_id         VARCHAR(50) NOT NULL REFERENCES shop(id) ON DELETE CASCADE,
    warehouse_id    VARCHAR(50) NOT NULL REFERENCES warehouse(id) ON DELETE RESTRICT,
    delta           INTEGER NOT NULL,
    resulting_stock INTEGER NOT NULL,
    reason          VARCHAR(50) NOT NULL,
    reference_type  VARCHAR(50),
    reference_id    VARCHAR(100),
    actor_user_id   VARCHAR(50) REFERENCES "user"(id) ON DELETE SET NULL,
    note            TEXT
);
CREATE INDEX IF NOT EXISTS inventory_movement_product_idx
  ON inventory_movement(product_id, warehouse_id);
CREATE INDEX IF NOT EXISTS inventory_movement_reference_idx
  ON inventory_movement(reference_type, reference_id);
CREATE INDEX IF NOT EXISTS inventory_movement_created_at_idx
  ON inventory_movement(created_at);

CREATE UNIQUE INDEX IF NOT EXISTS shipment_carrier_tracking_unique
  ON shipment(carrier, tracking_number)
  WHERE tracking_number IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS shipment_provider_reference_unique
  ON shipment(provider_reference)
  WHERE provider_reference IS NOT NULL;

DO $$
DECLARE conname TEXT;
BEGIN
    SELECT c.conname INTO conname
    FROM pg_constraint c
    JOIN pg_attribute a ON a.attnum = ANY(c.conkey) AND a.attrelid = c.conrelid
    WHERE c.conrelid = 'inventory'::regclass
      AND c.confrelid = 'warehouse'::regclass
      AND c.contype = 'f' AND a.attname = 'warehouse_id';
    IF conname IS NOT NULL THEN
        EXECUTE format('ALTER TABLE inventory DROP CONSTRAINT %I', conname);
    END IF;
END $$;
ALTER TABLE inventory
    ADD CONSTRAINT inventory_warehouse_id_fkey
    FOREIGN KEY (warehouse_id) REFERENCES warehouse(id) ON DELETE RESTRICT;

DO $$
DECLARE conname TEXT;
BEGIN
    SELECT c.conname INTO conname
    FROM pg_constraint c
    JOIN pg_attribute a ON a.attnum = ANY(c.conkey) AND a.attrelid = c.conrelid
    WHERE c.conrelid = 'stock_reservation'::regclass
      AND c.confrelid = 'warehouse'::regclass
      AND c.contype = 'f' AND a.attname = 'warehouse_id';
    IF conname IS NOT NULL THEN
        EXECUTE format('ALTER TABLE stock_reservation DROP CONSTRAINT %I', conname);
    END IF;
END $$;
ALTER TABLE stock_reservation
    ADD CONSTRAINT stock_reservation_warehouse_id_fkey
    FOREIGN KEY (warehouse_id) REFERENCES warehouse(id) ON DELETE SET NULL;

DO $$
DECLARE conname TEXT;
BEGIN
    SELECT c.conname INTO conname
    FROM pg_constraint c
    JOIN pg_attribute a ON a.attnum = ANY(c.conkey) AND a.attrelid = c.conrelid
    WHERE c.conrelid = 'stock_reservation'::regclass
      AND c.confrelid = 'order'::regclass
      AND c.contype = 'f' AND a.attname = 'order_id';
    IF conname IS NOT NULL THEN
        EXECUTE format('ALTER TABLE stock_reservation DROP CONSTRAINT %I', conname);
    END IF;
END $$;
ALTER TABLE stock_reservation
    ADD CONSTRAINT stock_reservation_order_id_fkey
    FOREIGN KEY (order_id) REFERENCES "order"(id) ON DELETE CASCADE;

-- ── Notification idempotency / preferences default ───────────────────────────
ALTER TABLE notification ADD COLUMN IF NOT EXISTS event_key VARCHAR(200);
CREATE UNIQUE INDEX IF NOT EXISTS notification_event_key_unique
  ON notification(event_key) WHERE event_key IS NOT NULL;
ALTER TABLE notification ALTER COLUMN channel SET DEFAULT 'IN_APP';

INSERT INTO notification_preference (id, created_at, user_id, event_type, channel)
SELECT
  substr(md5(user_id || ':DEFAULT'), 1, 50),
  created_at,
  user_id,
  'DEFAULT',
  upper(channel)
FROM (
  SELECT DISTINCT ON (user_id) user_id, channel, created_at
  FROM notification
  WHERE type = 'NOTIFICATION_PREFS'
  ORDER BY user_id, created_at DESC
) legacy
ON CONFLICT (user_id, event_type) DO NOTHING;

DELETE FROM notification_preference a USING notification_preference b
WHERE a.id > b.id
  AND a.user_id = b.user_id
  AND upper(a.event_type) = upper(b.event_type);
UPDATE notification_preference
SET event_type = upper(event_type), channel = upper(channel)
WHERE event_type <> upper(event_type) OR channel <> upper(channel);

-- ── Support SLA deadlines ────────────────────────────────────────────────────
ALTER TABLE support_ticket ADD COLUMN IF NOT EXISTS response_due_at TIMESTAMP;
ALTER TABLE support_ticket ADD COLUMN IF NOT EXISTS resolution_due_at TIMESTAMP;
UPDATE support_ticket
SET response_due_at = created_at + CASE priority
      WHEN 'URGENT' THEN INTERVAL '1 hour'
      WHEN 'HIGH' THEN INTERVAL '4 hours'
      WHEN 'NORMAL' THEN INTERVAL '24 hours'
      WHEN 'LOW' THEN INTERVAL '48 hours'
    END,
    resolution_due_at = created_at + CASE priority
      WHEN 'URGENT' THEN INTERVAL '4 hours'
      WHEN 'HIGH' THEN INTERVAL '24 hours'
      WHEN 'NORMAL' THEN INTERVAL '72 hours'
      WHEN 'LOW' THEN INTERVAL '120 hours'
    END
WHERE response_due_at IS NULL OR resolution_due_at IS NULL;

-- ── Gift-card redemption idempotency ─────────────────────────────────────────
DELETE FROM gift_card_redemption a USING gift_card_redemption b
WHERE a.gift_card_id = b.gift_card_id
  AND a.order_id = b.order_id
  AND a.amount > 0 AND b.amount > 0
  AND a.reversed_at IS NULL AND b.reversed_at IS NULL
  AND (a.created_at, a.id) > (b.created_at, b.id);
CREATE UNIQUE INDEX IF NOT EXISTS gift_card_redemption_card_order_positive_unique
  ON gift_card_redemption(gift_card_id, order_id)
  WHERE amount > 0 AND reversed_at IS NULL;

-- ── Seller payout snapshots / ledger / metadata / disputes / audit / invoices ─
CREATE TABLE IF NOT EXISTS seller_payout_line (
    id                        VARCHAR(50) PRIMARY KEY,
    created_at                TIMESTAMP NOT NULL DEFAULT (NOW() AT TIME ZONE 'utc'),
    updated_at                TIMESTAMP,
    payout_id                 VARCHAR(50) NOT NULL REFERENCES seller_payout(id) ON DELETE CASCADE,
    order_item_id             VARCHAR(50) NOT NULL REFERENCES order_item(id) ON DELETE CASCADE,
    product_id                VARCHAR(50) REFERENCES product(id) ON DELETE SET NULL,
    quantity                  INTEGER NOT NULL,
    net_amount                DECIMAL(12,2) NOT NULL,
    commission_rate           DECIMAL(5,2) NOT NULL,
    commission_amount         DECIMAL(12,2) NOT NULL,
    reversed_quantity         INTEGER NOT NULL DEFAULT 0,
    reversed_commission_amount DECIMAL(12,2) NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX IF NOT EXISTS seller_payout_line_payout_item_unique
  ON seller_payout_line(payout_id, order_item_id);
CREATE INDEX IF NOT EXISTS seller_payout_line_order_item_idx ON seller_payout_line(order_item_id);

CREATE TABLE IF NOT EXISTS seller_ledger_entry (
    id          VARCHAR(50) PRIMARY KEY,
    created_at  TIMESTAMP NOT NULL DEFAULT (NOW() AT TIME ZONE 'utc'),
    updated_at  TIMESTAMP,
    seller_id   VARCHAR(50) NOT NULL REFERENCES seller(id) ON DELETE CASCADE,
    order_id    VARCHAR(50) REFERENCES "order"(id) ON DELETE SET NULL,
    payout_id   VARCHAR(50) REFERENCES seller_payout(id) ON DELETE SET NULL,
    account     VARCHAR(40) NOT NULL,
    direction   VARCHAR(10) NOT NULL,
    amount      DECIMAL(12,2) NOT NULL,
    currency    VARCHAR(3) NOT NULL,
    entry_type  VARCHAR(40) NOT NULL,
    reference   VARCHAR(100)
);
CREATE INDEX IF NOT EXISTS seller_ledger_entry_seller_idx ON seller_ledger_entry(seller_id);
CREATE INDEX IF NOT EXISTS seller_ledger_entry_order_idx ON seller_ledger_entry(order_id);
CREATE INDEX IF NOT EXISTS seller_ledger_entry_payout_idx ON seller_ledger_entry(payout_id);

CREATE TABLE IF NOT EXISTS payout_request_metadata (
    id                 VARCHAR(50) PRIMARY KEY,
    created_at         TIMESTAMP NOT NULL DEFAULT (NOW() AT TIME ZONE 'utc'),
    updated_at         TIMESTAMP,
    request_id         VARCHAR(50) NOT NULL REFERENCES payout_request(id) ON DELETE CASCADE,
    seller_id          VARCHAR(50) NOT NULL REFERENCES seller(id) ON DELETE CASCADE,
    payout_method      VARCHAR(50),
    transfer_reference VARCHAR(150),
    approved_by        VARCHAR(50) REFERENCES "user"(id) ON DELETE SET NULL,
    approved_at        TIMESTAMP,
    paid_by            VARCHAR(50) REFERENCES "user"(id) ON DELETE SET NULL,
    paid_at            TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS payout_request_metadata_request_unique ON payout_request_metadata(request_id);
CREATE INDEX IF NOT EXISTS payout_request_metadata_seller_idx ON payout_request_metadata(seller_id);

CREATE TABLE IF NOT EXISTS dispute_message_attachment (
    id         VARCHAR(50) PRIMARY KEY,
    created_at TIMESTAMP NOT NULL DEFAULT (NOW() AT TIME ZONE 'utc'),
    updated_at TIMESTAMP,
    message_id VARCHAR(50) NOT NULL REFERENCES dispute_message(id) ON DELETE CASCADE,
    url        VARCHAR(1000) NOT NULL,
    sort_order INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS dispute_message_attachment_message_idx ON dispute_message_attachment(message_id);

CREATE TABLE IF NOT EXISTS commission_rule_version (
    id         VARCHAR(50) PRIMARY KEY,
    created_at TIMESTAMP NOT NULL DEFAULT (NOW() AT TIME ZONE 'utc'),
    updated_at TIMESTAMP,
    rule_id    VARCHAR(50) NOT NULL REFERENCES commission_rule(id) ON DELETE CASCADE,
    version    INTEGER NOT NULL DEFAULT 1
);
CREATE UNIQUE INDEX IF NOT EXISTS commission_rule_version_rule_unique ON commission_rule_version(rule_id);
INSERT INTO commission_rule_version (id, rule_id, version)
SELECT 'crv-' || id, id, 1 FROM commission_rule
ON CONFLICT (rule_id) DO NOTHING;

CREATE TABLE IF NOT EXISTS audit_log_integrity (
    id           VARCHAR(50) PRIMARY KEY,
    created_at   TIMESTAMP NOT NULL DEFAULT (NOW() AT TIME ZONE 'utc'),
    updated_at   TIMESTAMP,
    audit_log_id VARCHAR(50) NOT NULL REFERENCES audit_log(id) ON DELETE CASCADE,
    request_id   VARCHAR(100),
    prev_hash    VARCHAR(64),
    entry_hash   VARCHAR(64) NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS audit_log_integrity_log_unique ON audit_log_integrity(audit_log_id);

CREATE TABLE IF NOT EXISTS order_invoice (
    id             VARCHAR(50) PRIMARY KEY,
    created_at     TIMESTAMP NOT NULL DEFAULT (NOW() AT TIME ZONE 'utc'),
    updated_at     TIMESTAMP,
    order_id       VARCHAR(50) NOT NULL REFERENCES "order"(id) ON DELETE CASCADE,
    invoice_number VARCHAR(50) NOT NULL,
    issued_by      VARCHAR(50) REFERENCES "user"(id) ON DELETE SET NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS order_invoice_order_unique ON order_invoice(order_id);
CREATE UNIQUE INDEX IF NOT EXISTS order_invoice_number_unique ON order_invoice(invoice_number);

-- Legacy unused payout idempotency column (superseded by payout_request).
DROP INDEX IF EXISTS seller_payout_key_not_null;
ALTER TABLE seller_payout DROP COLUMN IF EXISTS payout_key;
