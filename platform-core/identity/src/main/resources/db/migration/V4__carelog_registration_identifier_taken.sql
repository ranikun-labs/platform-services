-- Persist the idempotency outcome for an identifier already taken, without creating an account.
-- Such a row keeps only the request fingerprint (login, email, name) and a password verifier so
-- replays of the same key resolve deterministically: same payload -> IDENTIFIER_TAKEN, else CONFLICT.
ALTER TABLE carelog_registration_operation
    ALTER COLUMN account_id DROP NOT NULL,
    ALTER COLUMN original_credential_revision DROP NOT NULL,
    ADD COLUMN identifier_taken_password_hash varchar(255),
    DROP CONSTRAINT carelog_registration_operation_state_check,
    ADD CONSTRAINT carelog_registration_operation_state_check
        CHECK (state IN ('PENDING', 'COMPLETED', 'CONFLICT', 'IDENTIFIER_TAKEN')),
    ADD CONSTRAINT carelog_registration_operation_shape_check CHECK (
        (state = 'IDENTIFIER_TAKEN' AND account_id IS NULL AND original_credential_revision IS NULL
            AND identifier_taken_password_hash IS NOT NULL)
        OR (state IN ('PENDING', 'COMPLETED', 'CONFLICT') AND account_id IS NOT NULL
            AND original_credential_revision IS NOT NULL AND identifier_taken_password_hash IS NULL)
    );
