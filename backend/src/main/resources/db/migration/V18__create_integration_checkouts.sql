-- A checkout is a private link with which a payer can start one payment of a merchant's integration (additive only).
-- It holds no result: a payment exists only once the payer pressed Pay, and its own row says how it went.
CREATE TABLE integration_checkouts (
    integration_id   UUID        NOT NULL,
    -- The merchant's reference. The payment gets the same one, so a checkout can never lead to two payments.
    client_reference UUID        NOT NULL,
    amount_cents     BIGINT      NOT NULL,
    -- SHA-256 of the 32 random bytes in the link, not of their text form. The link itself is never stored.
    token_sha256     BYTEA       NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_integration_checkouts PRIMARY KEY (integration_id, client_reference),
    -- Only integrations made in the portal are in that table, so an operator's binding can't have a checkout.
    CONSTRAINT fk_integration_checkouts_integration FOREIGN KEY (integration_id) REFERENCES merchant_integrations (id) ON DELETE RESTRICT,
    CONSTRAINT uk_integration_checkouts_token UNIQUE (token_sha256),
    CONSTRAINT ck_integration_checkouts_amount CHECK (amount_cents BETWEEN 1 AND 1000000000),
    CONSTRAINT ck_integration_checkouts_token CHECK (octet_length(token_sha256) = 32),
    CONSTRAINT ck_integration_checkouts_expiry CHECK (expires_at > created_at)
);

CREATE FUNCTION protect_integration_checkout() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.integration_id, NEW.client_reference, NEW.amount_cents, NEW.created_at)
        IS DISTINCT FROM (OLD.integration_id, OLD.client_reference, OLD.amount_cents, OLD.created_at) THEN
        RAISE EXCEPTION 'Only the link of a checkout and its expiry can change' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER integration_checkout_only_renews BEFORE UPDATE ON integration_checkouts
    FOR EACH ROW EXECUTE FUNCTION protect_integration_checkout();
