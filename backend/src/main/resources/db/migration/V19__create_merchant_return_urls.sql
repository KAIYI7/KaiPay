-- Where the payer's page may lead back to. A merchant asks for one address and an administrator approves it (additive only).
-- A payer's browser goes there. KaiPay itself never sends anything to it, so there is no secret and no proof of ownership.
CREATE TABLE merchant_return_urls (
    id           UUID         PRIMARY KEY,
    -- The order of a merchant's requests, which clocks can't promise.
    number       BIGINT       GENERATED ALWAYS AS IDENTITY,
    merchant_id  UUID         NOT NULL REFERENCES merchants (id) ON DELETE RESTRICT,
    url          VARCHAR(512) NOT NULL,
    state        VARCHAR(10)  NOT NULL,
    requested_by UUID         NOT NULL REFERENCES demo_users (id) ON DELETE RESTRICT,
    requested_at TIMESTAMPTZ  NOT NULL,
    -- The administrator who approved or rejected.
    decided_by   UUID         REFERENCES demo_users (id) ON DELETE RESTRICT,
    decided_at   TIMESTAMPTZ,
    ended_by     UUID         REFERENCES demo_users (id) ON DELETE RESTRICT,
    ended_at     TIMESTAMPTZ,
    reason_code  VARCHAR(40),
    CONSTRAINT ck_merchant_return_urls_state CHECK (state IN
        ('REQUESTED', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'REPLACED', 'REMOVED', 'REVOKED')),
    CONSTRAINT ck_merchant_return_urls_decision CHECK ((decided_by IS NULL) = (decided_at IS NULL)
        AND (decided_by IS NULL) = (state IN ('REQUESTED', 'WITHDRAWN'))),
    CONSTRAINT ck_merchant_return_urls_end CHECK ((ended_by IS NULL) = (ended_at IS NULL)
        AND (ended_at IS NOT NULL) = (state IN ('WITHDRAWN', 'REPLACED', 'REMOVED', 'REVOKED'))),
    CONSTRAINT ck_merchant_return_urls_reason CHECK ((reason_code IS NOT NULL) = (state IN ('REJECTED', 'REVOKED'))
        AND (reason_code IS NULL OR reason_code ~ '^[A-Z_]{1,40}$'))
);

CREATE UNIQUE INDEX ux_merchant_return_urls_open ON merchant_return_urls (merchant_id) WHERE state = 'REQUESTED';
CREATE UNIQUE INDEX ux_merchant_return_urls_approved ON merchant_return_urls (merchant_id) WHERE state = 'APPROVED';
CREATE INDEX ix_merchant_return_urls_merchant ON merchant_return_urls (merchant_id, number DESC);

CREATE FUNCTION protect_merchant_return_url() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.number, NEW.merchant_id, NEW.url, NEW.requested_by, NEW.requested_at)
        IS DISTINCT FROM (OLD.id, OLD.number, OLD.merchant_id, OLD.url, OLD.requested_by, OLD.requested_at) THEN
        RAISE EXCEPTION 'What was requested cannot change' USING ERRCODE = '23514';
    END IF;
    IF OLD.state <> 'REQUESTED' AND (NEW.decided_by, NEW.decided_at) IS DISTINCT FROM (OLD.decided_by, OLD.decided_at) THEN
        RAISE EXCEPTION 'A decision cannot change' USING ERRCODE = '23514';
    END IF;
    IF NOT (OLD.state = 'REQUESTED' AND NEW.state IN ('APPROVED', 'REJECTED', 'WITHDRAWN')
        OR OLD.state = 'APPROVED' AND NEW.state IN ('REPLACED', 'REMOVED', 'REVOKED')) THEN
        RAISE EXCEPTION 'A return address cannot move from % to %', OLD.state, NEW.state USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_merchant_return_urls_protect BEFORE UPDATE ON merchant_return_urls
    FOR EACH ROW EXECUTE FUNCTION protect_merchant_return_url();
