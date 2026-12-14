-- RPL-464: Shared Identity signup record (contract §3.11.2). One row per Private Beta application.
-- Additive only. Nothing writes this table until platform.identity.shared-signup.enabled is turned on,
-- and the feature is OFF by default.
--
-- account_id is NULL until the signup starts (state NOT_STARTED). The foreign key is DEFERRABLE INITIALLY
-- DEFERRED so that the winning signup transaction can claim the row with one conditional UPDATE first
-- (contract §3.11.3) and insert the INACTIVE account and credential afterwards in the same transaction.
-- A loser then matches zero rows without writing anything.
CREATE TABLE shared_signup (
    application_id varchar(43) PRIMARY KEY CHECK (application_id ~ '^[A-Za-z0-9_-]{43}$'),
    account_id uuid UNIQUE REFERENCES platform_accounts(id) DEFERRABLE INITIALLY DEFERRED,
    state varchar(16) NOT NULL CHECK (state IN ('NOT_STARTED', 'IN_PROGRESS', 'COMPLETED')),
    generation integer NOT NULL CHECK (generation >= 1),
    ticket_hash varchar(64) NOT NULL CHECK (ticket_hash ~ '^[0-9a-f]{64}$'),
    ticket_expires_at timestamptz NOT NULL,
    owner_hmac varchar(64) NOT NULL CHECK (owner_hmac ~ '^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT shared_signup_account_state_check CHECK ((state = 'NOT_STARTED') = (account_id IS NULL))
);

-- The ownership binding and the application id never change, generation only grows, and a row never
-- moves backwards (contract §3.11.2, §3.11.4, §3.11.5).
CREATE FUNCTION shared_signup_guard_update() RETURNS trigger AS $$
BEGIN
    IF NEW.application_id IS DISTINCT FROM OLD.application_id
            OR NEW.owner_hmac IS DISTINCT FROM OLD.owner_hmac THEN
        RAISE EXCEPTION 'shared_signup identity columns are immutable';
    END IF;
    IF NEW.generation < OLD.generation THEN
        RAISE EXCEPTION 'shared_signup generation cannot decrease';
    END IF;
    IF OLD.state = 'COMPLETED' AND NEW.state <> 'COMPLETED' THEN
        RAISE EXCEPTION 'shared_signup completed state is final';
    END IF;
    IF OLD.state = 'IN_PROGRESS' AND NEW.state = 'NOT_STARTED' THEN
        RAISE EXCEPTION 'shared_signup cannot return to NOT_STARTED';
    END IF;
    IF OLD.account_id IS NOT NULL AND NEW.account_id IS DISTINCT FROM OLD.account_id THEN
        RAISE EXCEPTION 'shared_signup account cannot change';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER shared_signup_guard_update_trigger
    BEFORE UPDATE ON shared_signup FOR EACH ROW
    EXECUTE FUNCTION shared_signup_guard_update();
