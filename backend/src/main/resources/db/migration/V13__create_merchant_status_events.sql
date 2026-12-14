-- =============================================================================
-- KaiPay V13: merchant lifecycle history (no existing row changes)
-- Every status change made through MerchantLifecycleService adds one event in
-- the same transaction. merchants.status stays the authority: direct SQL can
-- change it without an event. Merchants that existed before V13 have no event
-- until their first change, whose from_status records where they started.
-- =============================================================================

-- The application maps exactly these values. The migration fails here if a retained database holds any other.
ALTER TABLE merchants ADD CONSTRAINT ck_merchants_status CHECK (status IN ('ACTIVE', 'SUSPENDED', 'INACTIVE'));

-- Legacy synthetic field from V1: no code authenticates with it, so a new merchant has none.
ALTER TABLE merchants ALTER COLUMN api_key_hash DROP NOT NULL;

CREATE TABLE merchant_status_events (
    -- A merchant's latest event is its highest id: writers hold the merchant row lock, so ids follow commit order
    -- within one merchant. created_at is for display.
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    merchant_id UUID NOT NULL,
    from_status VARCHAR(20),
    to_status VARCHAR(20) NOT NULL,
    actor VARCHAR(100) NOT NULL,
    reason_code VARCHAR(40) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT fk_merchant_status_events_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id) ON DELETE RESTRICT,
    -- The database's last guard for the transition map in MerchantStatus. A null from_status is a creation.
    CONSTRAINT ck_merchant_status_events_transition CHECK (
        (from_status IS NULL AND to_status = 'ACTIVE')
        OR (from_status IS NOT NULL AND (from_status, to_status) IN (
            ('ACTIVE', 'SUSPENDED'), ('ACTIVE', 'INACTIVE'),
            ('SUSPENDED', 'ACTIVE'), ('SUSPENDED', 'INACTIVE'),
            ('INACTIVE', 'ACTIVE')))
    ),
    CONSTRAINT ck_merchant_status_events_actor CHECK (actor ~ '^[A-Za-z0-9_-]{1,100}$'),
    CONSTRAINT ck_merchant_status_events_reason CHECK (reason_code ~ '^[A-Z_]{1,40}$')
);

CREATE INDEX idx_merchant_status_events_merchant ON merchant_status_events (merchant_id, id DESC);

-- History is corrected by a later event, never by an edit. Deletion is not blocked here; no application code deletes.
CREATE FUNCTION protect_merchant_status_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Merchant status events are immutable' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER merchant_status_event_immutable BEFORE UPDATE ON merchant_status_events
    FOR EACH ROW EXECUTE FUNCTION protect_merchant_status_event();
