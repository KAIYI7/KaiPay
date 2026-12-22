-- =============================================================================
-- KaiPay V16: a merchant user creates API keys for their merchant (additive only)
-- The credential is shown once and never stored; only its SHA-256 is.
-- =============================================================================

-- One integration per merchant, made together with its first key. Its ID is part of the key of every payment it
-- creates, so neither the ID nor the merchant or customer behind it may ever change.
CREATE TABLE merchant_integrations (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_merchant_integrations_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_integrations_customer FOREIGN KEY (customer_id) REFERENCES customers (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_integrations_creator FOREIGN KEY (created_by) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT uk_merchant_integrations_merchant UNIQUE (merchant_id)
);

CREATE TABLE merchant_integration_keys (
    -- 'm_' keeps these apart from key IDs in the operator's configuration, which may not start with it.
    key_id VARCHAR(32) PRIMARY KEY,
    integration_id UUID NOT NULL,
    -- SHA-256 of the 32 random bytes, not of their text form.
    secret_sha256 BYTEA NOT NULL,
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    -- A revoked key names either the merchant user or the operator who ran the command, with their reason.
    revoked_by UUID,
    revoked_operator VARCHAR(100),
    revoke_reason VARCHAR(40),
    CONSTRAINT fk_merchant_integration_keys_integration FOREIGN KEY (integration_id) REFERENCES merchant_integrations (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_integration_keys_creator FOREIGN KEY (created_by) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_integration_keys_revoker FOREIGN KEY (revoked_by) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT uk_merchant_integration_keys_secret UNIQUE (secret_sha256),
    CONSTRAINT ck_merchant_integration_keys_id CHECK (key_id ~ '^m_[0-9a-f]{16}$'),
    CONSTRAINT ck_merchant_integration_keys_secret CHECK (octet_length(secret_sha256) = 32),
    CONSTRAINT ck_merchant_integration_keys_operator CHECK (revoked_operator ~ '^[A-Za-z0-9_-]{1,100}$'),
    CONSTRAINT ck_merchant_integration_keys_reason CHECK (revoke_reason ~ '^[A-Z_]{1,40}$'),
    CONSTRAINT ck_merchant_integration_keys_operator_reason CHECK ((revoked_operator IS NULL) = (revoke_reason IS NULL)),
    CONSTRAINT ck_merchant_integration_keys_revoker CHECK (num_nonnulls(revoked_by, revoked_operator)
        = CASE WHEN revoked_at IS NULL THEN 0 ELSE 1 END),
    CONSTRAINT ck_merchant_integration_keys_revoked_time CHECK (revoked_at >= created_at)
);
CREATE INDEX idx_merchant_integration_keys_integration ON merchant_integration_keys (integration_id, created_at DESC);

CREATE FUNCTION protect_merchant_integration() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'A merchant integration never changes' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER merchant_integration_never_changes BEFORE UPDATE ON merchant_integrations
    FOR EACH ROW EXECUTE FUNCTION protect_merchant_integration();

-- A key changes once, from active to revoked. Deletion is not blocked here; no application code deletes.
CREATE FUNCTION protect_merchant_integration_key() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.revoked_at IS NOT NULL OR NEW.revoked_at IS NULL OR NEW.key_id <> OLD.key_id
        OR NEW.integration_id <> OLD.integration_id OR NEW.secret_sha256 <> OLD.secret_sha256
        OR NEW.created_by <> OLD.created_by OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'A merchant integration key changes only once, from active to revoked' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER merchant_integration_key_revoked_once BEFORE UPDATE ON merchant_integration_keys
    FOR EACH ROW EXECUTE FUNCTION protect_merchant_integration_key();
