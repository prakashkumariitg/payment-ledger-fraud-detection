-- Holds: held transfers reserve funds without journal entries; pending_debits is computed from them.
CREATE INDEX transfers_held_source_idx ON transfers (source_account_id) WHERE status = 'held';
CREATE INDEX transfers_held_expiry_idx ON transfers (hold_expires_at) WHERE status = 'held';

-- Reversals: a new opposite transfer that points at the original. A transfer can be reversed at most once.
ALTER TABLE transfers ADD COLUMN reverses_transfer_id text REFERENCES transfers (id);
CREATE UNIQUE INDEX transfers_reversed_once ON transfers (reverses_transfer_id) WHERE reverses_transfer_id IS NOT NULL;
