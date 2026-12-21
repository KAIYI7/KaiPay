-- =============================================================================
-- KaiPay V15: an administrator invites a merchant user (additive only)
-- An invitation is not an account. Only accepting it creates one, in the same
-- transaction that closes the invitation. The setup code itself is never stored.
-- =============================================================================

CREATE TABLE merchant_user_invitations (
    id UUID PRIMARY KEY,
    -- Lower case only, so two invited names cannot differ only by case; no '@', so nobody types an email address.
    username VARCHAR(50) NOT NULL,
    -- SHA-256 of the setup code. The code is shown once to the inviting administrator.
    code_hash BYTEA NOT NULL,
    -- An open invitation past expires_at is expired; it is marked EXPIRED when its username is invited again.
    status VARCHAR(20) NOT NULL,
    invited_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    closed_at TIMESTAMPTZ,
    cancelled_by UUID,
    -- The account that accepting created.
    user_id UUID,
    CONSTRAINT fk_merchant_user_invitations_inviter FOREIGN KEY (invited_by) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_user_invitations_canceller FOREIGN KEY (cancelled_by) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_user_invitations_user FOREIGN KEY (user_id) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT uk_merchant_user_invitations_code UNIQUE (code_hash),
    CONSTRAINT uk_merchant_user_invitations_user UNIQUE (user_id),
    CONSTRAINT ck_merchant_user_invitations_username CHECK (username ~ '^[a-z0-9._-]{3,50}$'),
    CONSTRAINT ck_merchant_user_invitations_code CHECK (octet_length(code_hash) = 32),
    CONSTRAINT ck_merchant_user_invitations_status CHECK (status IN ('OPEN', 'ACCEPTED', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT ck_merchant_user_invitations_expiry CHECK (expires_at > created_at),
    CONSTRAINT ck_merchant_user_invitations_closed CHECK ((closed_at IS NULL) = (status = 'OPEN')),
    -- Accepted and cancelled before the expiry, marked expired after it.
    CONSTRAINT ck_merchant_user_invitations_closed_time CHECK (closed_at IS NULL OR (closed_at >= created_at
        AND (status = 'EXPIRED') = (closed_at >= expires_at))),
    CONSTRAINT ck_merchant_user_invitations_cancelled CHECK ((cancelled_by IS NOT NULL) = (status = 'CANCELLED')),
    CONSTRAINT ck_merchant_user_invitations_accepted CHECK ((user_id IS NOT NULL) = (status = 'ACCEPTED'))
);

-- One open invitation per username, so two administrators inviting the same name cannot both succeed.
CREATE UNIQUE INDEX ux_merchant_user_invitations_open ON merchant_user_invitations (username) WHERE status = 'OPEN';
CREATE INDEX idx_merchant_user_invitations_created ON merchant_user_invitations (created_at DESC, id);

-- The row is its own history: it changes once, from OPEN to closed, and what it says about the invitation never changes.
-- Deletion is not blocked here; no application code deletes.
CREATE FUNCTION protect_merchant_user_invitation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status <> 'OPEN' OR NEW.status = 'OPEN' OR NEW.id <> OLD.id OR NEW.username <> OLD.username
        OR NEW.code_hash <> OLD.code_hash OR NEW.invited_by <> OLD.invited_by OR NEW.created_at <> OLD.created_at
        OR NEW.expires_at <> OLD.expires_at THEN
        RAISE EXCEPTION 'A merchant user invitation changes only once, from OPEN to closed' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER merchant_user_invitation_closes_once BEFORE UPDATE ON merchant_user_invitations
    FOR EACH ROW EXECUTE FUNCTION protect_merchant_user_invitation();
