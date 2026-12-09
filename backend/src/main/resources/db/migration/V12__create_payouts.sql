-- =============================================================================
-- KaiPay V12: simulated merchant payouts (additive; no existing row changes)
-- A payout pays a merchant's not-yet-paid-out liability journals posted before
-- its cutoff. No bank, file or real transfer exists: PAID is a simulated step.
-- =============================================================================

CREATE TABLE payouts (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id) ON DELETE RESTRICT,
    cutoff TIMESTAMPTZ NOT NULL,
    amount_cents BIGINT NOT NULL CHECK (amount_cents > 0),
    currency VARCHAR(3) NOT NULL CHECK (currency = 'MYR'),
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'PAID', 'FAILED')),
    item_count INTEGER NOT NULL CHECK (item_count > 0),
    create_journal_id UUID NOT NULL UNIQUE REFERENCES journals(id) ON DELETE RESTRICT,
    paid_journal_id UUID UNIQUE REFERENCES journals(id) ON DELETE RESTRICT,
    failed_journal_id UUID UNIQUE REFERENCES journals(id) ON DELETE RESTRICT,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ,
    -- One payout per merchant and cycle: re-running a cutoff returns the existing payout.
    CONSTRAINT uk_payouts_merchant_cutoff UNIQUE (merchant_id, cutoff),
    CONSTRAINT uk_payouts_id_merchant UNIQUE (id, merchant_id),
    CONSTRAINT ck_payouts_distinct_journals CHECK (
        paid_journal_id IS DISTINCT FROM create_journal_id AND failed_journal_id IS DISTINCT FROM create_journal_id
    ),
    -- The status decides which terminal journal exists; PAID and FAILED are exclusive.
    -- That an item is never a payout's own create journal is enforced by the selection query, not here.
    CONSTRAINT ck_payouts_status_journals CHECK (
        (status = 'PENDING' AND paid_journal_id IS NULL AND failed_journal_id IS NULL AND completed_at IS NULL)
        OR (status = 'PAID' AND paid_journal_id IS NOT NULL AND failed_journal_id IS NULL AND completed_at IS NOT NULL)
        OR (status = 'FAILED' AND failed_journal_id IS NOT NULL AND paid_journal_id IS NULL AND completed_at IS NOT NULL)
    )
);

CREATE INDEX idx_payouts_cutoff_status ON payouts (cutoff, status);

CREATE TABLE payout_items (
    id UUID PRIMARY KEY,
    payout_id UUID NOT NULL,
    merchant_id UUID NOT NULL,
    -- The database's last guard: a journal is paid out at most once.
    journal_id UUID NOT NULL UNIQUE REFERENCES journals(id) ON DELETE RESTRICT,
    -- Signed effect on the merchant liability account: credits minus debits.
    amount_cents BIGINT NOT NULL CHECK (amount_cents <> 0),
    source_type VARCHAR(50) NOT NULL CHECK (source_type IN ('PAYMENT_CAPTURE', 'PAYMENT_REFUND', 'SETTLEMENT')),
    posted_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_payout_items_payout_merchant FOREIGN KEY (payout_id, merchant_id)
        REFERENCES payouts (id, merchant_id) ON DELETE RESTRICT
);

CREATE INDEX idx_payout_items_payout ON payout_items (payout_id);
