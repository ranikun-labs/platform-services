-- RPL-447: account lifecycle states and the per-account version used by the DynamoDB mirror.
-- Additive only: existing rows keep their status and receive version 0.
-- WITHDRAWN is accepted by the CHECK, but no transition path to it is opened yet (contract §3.9).
ALTER TABLE platform_accounts ADD COLUMN version bigint NOT NULL DEFAULT 0;

ALTER TABLE platform_accounts DROP CONSTRAINT platform_accounts_status_check;
ALTER TABLE platform_accounts ADD CONSTRAINT platform_accounts_status_check
    CHECK (status IN ('ACTIVE', 'INACTIVE', 'SUSPENDED', 'WITHDRAWN'));
