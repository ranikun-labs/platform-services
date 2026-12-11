-- RPL-447·RPL-464: Dev AI access eligibility (contract §3.10, O-18) as the Aurora source of truth.
-- Additive only. Existing rows stay NULL, which means "not granted" and every eligibility check denies.
-- The account version column already exists (V4) and is shared with the account status transitions,
-- so it is not added again here.
-- Feature stays OFF: no code path grants a value yet, and no route reads this column.
ALTER TABLE platform_accounts ADD COLUMN dev_ai_access varchar(16);

ALTER TABLE platform_accounts ADD CONSTRAINT platform_accounts_dev_ai_access_check
    CHECK (dev_ai_access IN ('GRANTED', 'REVOKED'));
