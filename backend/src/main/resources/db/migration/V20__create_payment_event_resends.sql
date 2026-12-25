-- One row for each time KaiPay sent the event of an unfinished payment again (additive only, no existing row changes).
CREATE TABLE payment_event_resends (
    outbox_id             UUID        NOT NULL REFERENCES payment_events_outbox (id) ON DELETE RESTRICT,
    -- The first, second or third time. As part of the key, it keeps two instances from counting the same time twice.
    number                INTEGER     NOT NULL,
    -- No foreign key: its check would lock the payment, and recovery must never make a payment wait.
    payment_id            UUID        NOT NULL,
    -- What KaiPay knew at that moment.
    payment_status        VARCHAR(20) NOT NULL,
    answer                VARCHAR(30) NOT NULL,
    -- The outbox keeps only the latest publication.
    previous_published_at TIMESTAMPTZ NOT NULL,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_payment_event_resends PRIMARY KEY (outbox_id, number),
    CONSTRAINT ck_payment_event_resends_number CHECK (number > 0),
    CONSTRAINT ck_payment_event_resends_state CHECK ((payment_status, answer) IN (
        ('CREATED', 'NONE'), ('PROCESSING', 'UNRESOLVED'),
        ('PROCESSING', 'APPROVED'), ('PROCESSING', 'DECLINED'), ('PROCESSING', 'REJECTED_NO_ACCEPTANCE')))
);

-- Deletion is not blocked here, as for the other histories; no application code deletes.
CREATE FUNCTION protect_payment_event_resend() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Payment event resends are immutable' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER trg_payment_event_resends_protect BEFORE UPDATE ON payment_event_resends
    FOR EACH ROW EXECUTE FUNCTION protect_payment_event_resend();
