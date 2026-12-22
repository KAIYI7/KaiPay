-- A merchant asks for one callback URL and an administrator approves it. Additive: V10's tables and rows are not changed.
-- An activated request points to its row in merchant_webhook_endpoints; deliveries work from there as before.
CREATE TABLE merchant_webhook_requests (
    id           UUID         PRIMARY KEY,
    -- The order of a merchant's requests, which clocks can't promise. One is open at a time, so it is also their history.
    number       BIGINT       GENERATED ALWAYS AS IDENTITY,
    merchant_id  UUID         NOT NULL REFERENCES merchants (id) ON DELETE RESTRICT,
    url          VARCHAR(512) NOT NULL,
    state        VARCHAR(10)  NOT NULL,
    -- Set for a new secret for a URL that is already approved: the callback it continues.
    rotates      UUID         REFERENCES merchant_webhook_requests (id) ON DELETE RESTRICT,
    requested_by UUID         NOT NULL REFERENCES demo_users (id) ON DELETE RESTRICT,
    requested_at TIMESTAMPTZ  NOT NULL,
    -- The administrator who approved or rejected.
    decided_by   UUID         REFERENCES demo_users (id) ON DELETE RESTRICT,
    decided_at   TIMESTAMPTZ,
    key_id       UUID         UNIQUE,
    -- Names the key and the master key it is calculated from. It is not a secret.
    secret_ref   VARCHAR(100) UNIQUE,
    endpoint_id  UUID         UNIQUE,
    ended_by     UUID         REFERENCES demo_users (id) ON DELETE RESTRICT,
    ended_at     TIMESTAMPTZ,
    reason_code  VARCHAR(40),
    FOREIGN KEY (merchant_id, endpoint_id) REFERENCES merchant_webhook_endpoints (merchant_id, id) ON DELETE RESTRICT,
    CONSTRAINT ck_merchant_webhook_requests_state CHECK (state IN
        ('REQUESTED', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'ACTIVATED', 'DISABLED', 'REVOKED', 'REPLACED')),
    CONSTRAINT ck_merchant_webhook_requests_decision CHECK ((decided_by IS NULL) = (decided_at IS NULL)
        AND (state <> 'REQUESTED' OR (decided_by IS NULL AND rotates IS NULL))
        -- Past REQUESTED, either an administrator decided or it continues an approved callback.
        AND (state IN ('REQUESTED', 'WITHDRAWN') OR (rotates IS NULL) = (decided_by IS NOT NULL))),
    CONSTRAINT ck_merchant_webhook_requests_key CHECK ((key_id IS NULL) = (secret_ref IS NULL)
        AND (state NOT IN ('REQUESTED', 'REJECTED') OR key_id IS NULL)
        AND (secret_ref IS NULL OR secret_ref ~ '^portal-v1_[0-9a-f]{16}_[0-9a-f-]{36}$')),
    CONSTRAINT ck_merchant_webhook_requests_endpoint CHECK ((endpoint_id IS NULL OR key_id IS NOT NULL)
        AND (state = 'REVOKED' OR (endpoint_id IS NOT NULL) = (state IN ('ACTIVATED', 'DISABLED', 'REPLACED')))),
    CONSTRAINT ck_merchant_webhook_requests_end CHECK ((ended_by IS NULL) = (ended_at IS NULL)
        AND (ended_at IS NOT NULL) = (state IN ('WITHDRAWN', 'DISABLED', 'REVOKED', 'REPLACED'))),
    CONSTRAINT ck_merchant_webhook_requests_reason CHECK ((reason_code IS NOT NULL) = (state IN ('REJECTED', 'REVOKED'))
        AND (reason_code IS NULL OR reason_code ~ '^[A-Z_]{1,40}$'))
);

CREATE UNIQUE INDEX ux_merchant_webhook_requests_open ON merchant_webhook_requests (merchant_id)
    WHERE state IN ('REQUESTED', 'APPROVED');
CREATE UNIQUE INDEX ux_merchant_webhook_requests_active ON merchant_webhook_requests (merchant_id) WHERE state = 'ACTIVATED';
CREATE INDEX ix_merchant_webhook_requests_merchant ON merchant_webhook_requests (merchant_id, number DESC);

CREATE FUNCTION protect_merchant_webhook_request() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.number, NEW.merchant_id, NEW.url, NEW.rotates, NEW.requested_by, NEW.requested_at)
        IS DISTINCT FROM (OLD.id, OLD.number, OLD.merchant_id, OLD.url, OLD.rotates, OLD.requested_by, OLD.requested_at) THEN
        RAISE EXCEPTION 'What was requested cannot change' USING ERRCODE = '23514';
    END IF;
    IF OLD.state <> 'REQUESTED' AND (NEW.decided_by, NEW.decided_at) IS DISTINCT FROM (OLD.decided_by, OLD.decided_at) THEN
        RAISE EXCEPTION 'A decision cannot change' USING ERRCODE = '23514';
    END IF;
    IF (NEW.key_id, NEW.secret_ref) IS DISTINCT FROM (OLD.key_id, OLD.secret_ref)
        AND NOT (OLD.state = 'APPROVED' AND NEW.state = 'APPROVED') THEN
        RAISE EXCEPTION 'A callback key changes only before activation' USING ERRCODE = '23514';
    END IF;
    IF OLD.endpoint_id IS NOT NULL AND NEW.endpoint_id IS DISTINCT FROM OLD.endpoint_id THEN
        RAISE EXCEPTION 'An activated endpoint cannot change' USING ERRCODE = '23514';
    END IF;
    IF NOT (OLD.state = 'APPROVED' AND NEW.state = 'APPROVED'
        OR OLD.state = 'REQUESTED' AND NEW.state IN ('APPROVED', 'REJECTED', 'WITHDRAWN')
        OR OLD.state = 'APPROVED' AND NEW.state IN ('ACTIVATED', 'WITHDRAWN', 'REVOKED')
        OR OLD.state = 'ACTIVATED' AND NEW.state IN ('DISABLED', 'REVOKED', 'REPLACED')
        -- The merchant can set up a disabled address again without a review, unless it is revoked or replaced.
        OR OLD.state = 'DISABLED' AND NEW.state IN ('REVOKED', 'REPLACED')) THEN
        RAISE EXCEPTION 'A callback request cannot move from % to %', OLD.state, NEW.state USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_merchant_webhook_requests_protect BEFORE UPDATE ON merchant_webhook_requests
    FOR EACH ROW EXECUTE FUNCTION protect_merchant_webhook_request();

-- Test events. They have no payment, so they don't fit merchant_webhook_deliveries. Each is sent once.
CREATE TABLE merchant_webhook_tests (
    -- Also the event ID that the receiver sees.
    id           UUID        PRIMARY KEY,
    request_id   UUID        NOT NULL REFERENCES merchant_webhook_requests (id) ON DELETE RESTRICT,
    key_id       UUID        NOT NULL,
    started_by   UUID        NOT NULL REFERENCES demo_users (id) ON DELETE RESTRICT,
    started_at   TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    result       VARCHAR(40) NOT NULL,
    http_status  INTEGER,
    -- The receiver showed that it has the signing secret.
    proven       BOOLEAN     NOT NULL DEFAULT FALSE,
    CONSTRAINT ck_merchant_webhook_tests_result CHECK (result ~ '^[A-Z_]{1,40}$' AND (result = 'STARTED') = (completed_at IS NULL)),
    CONSTRAINT ck_merchant_webhook_tests_status CHECK (http_status BETWEEN 100 AND 599),
    CONSTRAINT ck_merchant_webhook_tests_proven CHECK (NOT proven OR result = 'ACCEPTED')
);
CREATE INDEX ix_merchant_webhook_tests_request ON merchant_webhook_tests (request_id, started_at DESC);

CREATE FUNCTION protect_merchant_webhook_test() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.result <> 'STARTED' OR (NEW.id, NEW.request_id, NEW.key_id, NEW.started_by, NEW.started_at)
        IS DISTINCT FROM (OLD.id, OLD.request_id, OLD.key_id, OLD.started_by, OLD.started_at) THEN
        RAISE EXCEPTION 'A test result cannot change' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_merchant_webhook_tests_protect BEFORE UPDATE ON merchant_webhook_tests
    FOR EACH ROW EXECUTE FUNCTION protect_merchant_webhook_test();
