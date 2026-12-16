-- =============================================================================
-- KaiPay V14: simulated merchant applications and their review (additive only)
-- An application is not a merchant. Only an approval creates one, in the same
-- transaction that marks the application APPROVED. Every value is synthetic.
-- =============================================================================

CREATE TABLE merchant_applications (
    id UUID PRIMARY KEY,
    applicant_user_id UUID NOT NULL,
    status VARCHAR(20) NOT NULL,
    -- Goes up by one with every change. A request names the version it saw, so a stale one is refused.
    version INTEGER NOT NULL,
    legal_name VARCHAR(100) NOT NULL,
    business_type VARCHAR(40) NOT NULL,
    registration_number VARCHAR(12) NOT NULL,
    contact_email VARCHAR(150) NOT NULL,
    website VARCHAR(200),
    description VARCHAR(200) NOT NULL,
    -- Result of the simulated registry check for the current details: evidence, not a decision.
    registry_check VARCHAR(20) NOT NULL,
    -- Why the application has its current status.
    reason_code VARCHAR(40),
    -- Who recommended the current submission. Any move other than the approval clears it; the history keeps it.
    recommended_by UUID,
    approved_by UUID,
    merchant_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    -- A final application never changes again, so this is then its decision time.
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT fk_merchant_applications_applicant FOREIGN KEY (applicant_user_id) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_applications_recommender FOREIGN KEY (recommended_by) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_applications_approver FOREIGN KEY (approved_by) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_applications_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id) ON DELETE RESTRICT,
    CONSTRAINT uk_merchant_applications_merchant UNIQUE (merchant_id),
    CONSTRAINT ck_merchant_applications_status CHECK (status IN ('SUBMITTED', 'IN_REVIEW', 'PENDING_APPROVAL',
        'CHANGES_REQUESTED', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT ck_merchant_applications_version CHECK (version >= 1),
    CONSTRAINT ck_merchant_applications_business_type CHECK (business_type IN ('RETAIL', 'FOOD_AND_BEVERAGE',
        'PROFESSIONAL_SERVICES', 'DIGITAL_GOODS', 'EDUCATION', 'TRAVEL', 'OTHER')),
    CONSTRAINT ck_merchant_applications_registration CHECK (registration_number ~ '^SIM-[0-9]{8}$'),
    CONSTRAINT ck_merchant_applications_registry CHECK (registry_check IN ('MATCH', 'NAME_MISMATCH', 'NOT_FOUND')),
    CONSTRAINT ck_merchant_applications_reason CHECK (reason_code ~ '^[A-Z_]{1,40}$'),
    -- A request for changes, a rejection and an approval against the registry check each need a reason; nothing else has one.
    CONSTRAINT ck_merchant_applications_reason_present CHECK ((reason_code IS NOT NULL)
        = (status IN ('CHANGES_REQUESTED', 'REJECTED') OR (status = 'APPROVED' AND registry_check <> 'MATCH'))),
    CONSTRAINT ck_merchant_applications_recommended CHECK ((recommended_by IS NOT NULL) = (status IN ('PENDING_APPROVAL', 'APPROVED'))),
    CONSTRAINT ck_merchant_applications_approved CHECK ((approved_by IS NOT NULL) = (status = 'APPROVED')),
    CONSTRAINT ck_merchant_applications_activated CHECK ((merchant_id IS NOT NULL) = (status = 'APPROVED')),
    -- Two people: whoever recommended an application cannot approve it.
    CONSTRAINT ck_merchant_applications_four_eyes CHECK (approved_by <> recommended_by)
);

-- One open application per user, so a double submission cannot create two.
CREATE UNIQUE INDEX ux_merchant_applications_open ON merchant_applications (applicant_user_id)
    WHERE status IN ('SUBMITTED', 'IN_REVIEW', 'PENDING_APPROVAL', 'CHANGES_REQUESTED');
CREATE INDEX idx_merchant_applications_applicant ON merchant_applications (applicant_user_id, created_at DESC, id);

CREATE TABLE merchant_application_events (
    application_id UUID NOT NULL,
    -- The version this change produced. With the key below, each version has at most one event and the order is exact.
    version INTEGER NOT NULL,
    from_status VARCHAR(20),
    to_status VARCHAR(20) NOT NULL,
    actor_user_id UUID NOT NULL,
    reason_code VARCHAR(40),
    -- The check result of each submission, so a resubmission cannot hide an earlier failed check.
    registry_check VARCHAR(20),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT pk_merchant_application_events PRIMARY KEY (application_id, version),
    CONSTRAINT fk_merchant_application_events_application FOREIGN KEY (application_id) REFERENCES merchant_applications (id) ON DELETE RESTRICT,
    CONSTRAINT fk_merchant_application_events_actor FOREIGN KEY (actor_user_id) REFERENCES demo_users (id) ON DELETE RESTRICT,
    CONSTRAINT ck_merchant_application_events_version CHECK (version >= 1 AND (version = 1) = (from_status IS NULL)),
    -- The database's last guard for the transition map in ApplicationStatus. A null from_status is the first submission.
    CONSTRAINT ck_merchant_application_events_transition CHECK (
        (from_status IS NULL AND to_status = 'SUBMITTED')
        OR (from_status IS NOT NULL AND (from_status, to_status) IN (
            ('SUBMITTED', 'IN_REVIEW'), ('SUBMITTED', 'REJECTED'), ('SUBMITTED', 'WITHDRAWN'),
            ('IN_REVIEW', 'PENDING_APPROVAL'), ('IN_REVIEW', 'CHANGES_REQUESTED'), ('IN_REVIEW', 'REJECTED'),
            ('PENDING_APPROVAL', 'APPROVED'), ('PENDING_APPROVAL', 'CHANGES_REQUESTED'), ('PENDING_APPROVAL', 'REJECTED'),
            ('CHANGES_REQUESTED', 'SUBMITTED'), ('CHANGES_REQUESTED', 'REJECTED'), ('CHANGES_REQUESTED', 'WITHDRAWN')))
    ),
    CONSTRAINT ck_merchant_application_events_reason CHECK (reason_code ~ '^[A-Z_]{1,40}$'),
    -- An approval has a reason only when it overrides the registry check, which the application row enforces.
    CONSTRAINT ck_merchant_application_events_reason_present CHECK (to_status = 'APPROVED'
        OR (reason_code IS NOT NULL) = (to_status IN ('CHANGES_REQUESTED', 'REJECTED'))),
    CONSTRAINT ck_merchant_application_events_registry CHECK (registry_check IN ('MATCH', 'NAME_MISMATCH', 'NOT_FOUND')),
    CONSTRAINT ck_merchant_application_events_registry_present CHECK ((registry_check IS NOT NULL) = (to_status = 'SUBMITTED'))
);

-- History is never edited. Deletion is not blocked here; no application code deletes.
CREATE FUNCTION protect_merchant_application_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Merchant application events are immutable' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER merchant_application_event_immutable BEFORE UPDATE ON merchant_application_events
    FOR EACH ROW EXECUTE FUNCTION protect_merchant_application_event();
