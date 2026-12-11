-- V1: core ledger tables.
-- Golden rule: never edit this file after it has been applied anywhere. Add V2__..., V3__... instead.

-- ---------------------------------------------------------------------------
-- Accounts
-- 'user' accounts belong to people and must never go negative (enforced in the service, with row locks).
-- 'system' accounts (e.g. external funding) represent money entering or leaving the ledger and may go negative.
-- ---------------------------------------------------------------------------
CREATE TABLE accounts (
    id          text        PRIMARY KEY CHECK (id ~ '^acc_[0-9A-HJKMNP-TV-Z]{26}$'),
    owner_name  text        NOT NULL CHECK (length(owner_name) BETWEEN 1 AND 200),
    currency    char(3)     NOT NULL CHECK (currency = 'INR'),
    type        text        NOT NULL CHECK (type IN ('user', 'system')),
    status      text        NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'frozen', 'closed')),
    metadata    jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at  timestamptz NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------
-- Transfers: one row per requested money movement, whatever its outcome.
-- Money is always bigint minor units (paise). 12550 = ₹125.50.
-- ---------------------------------------------------------------------------
CREATE TABLE transfers (
    id                      text        PRIMARY KEY CHECK (id ~ '^trf_[0-9A-HJKMNP-TV-Z]{26}$'),
    source_account_id       text        NOT NULL REFERENCES accounts (id),
    destination_account_id  text        NOT NULL REFERENCES accounts (id),
    amount                  bigint      NOT NULL CHECK (amount > 0),
    currency                char(3)     NOT NULL CHECK (currency = 'INR'),
    status                  text        NOT NULL CHECK (status IN ('posted', 'held', 'voided', 'expired', 'blocked')),
    description             text        CHECK (length(description) <= 500),
    -- Fraud decision (filled from the risk service from 23 Dec; null until then).
    risk_decision           text        CHECK (risk_decision IN ('approve', 'hold', 'block')),
    risk_score              numeric(5, 4) CHECK (risk_score BETWEEN 0 AND 1),
    risk_source             text        CHECK (risk_source IN ('model', 'rules_fallback')),
    risk_model_version      text,
    risk_reasons            jsonb       NOT NULL DEFAULT '[]'::jsonb,
    hold_expires_at         timestamptz,
    metadata                jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at              timestamptz NOT NULL DEFAULT now(),
    updated_at              timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT transfers_distinct_accounts CHECK (source_account_id <> destination_account_id),
    CONSTRAINT transfers_held_needs_expiry CHECK (status <> 'held' OR hold_expires_at IS NOT NULL)
);

CREATE INDEX transfers_source_idx      ON transfers (source_account_id, id DESC);
CREATE INDEX transfers_destination_idx ON transfers (destination_account_id, id DESC);

-- ---------------------------------------------------------------------------
-- Journal entries: the source of truth. balance(account) = credits - debits.
-- Append-only: corrections are new reversal entries, never edits.
-- ---------------------------------------------------------------------------
CREATE TABLE journal_entries (
    id                  text        PRIMARY KEY CHECK (id ~ '^ent_[0-9A-HJKMNP-TV-Z]{26}$'),
    transfer_id         text        NOT NULL REFERENCES transfers (id),
    account_id          text        NOT NULL REFERENCES accounts (id),
    direction           text        NOT NULL CHECK (direction IN ('debit', 'credit')),
    amount              bigint      NOT NULL CHECK (amount > 0),
    currency            char(3)     NOT NULL CHECK (currency = 'INR'),
    reverses_entry_id   text        REFERENCES journal_entries (id),
    created_at          timestamptz NOT NULL DEFAULT now()
);

-- ULIDs sort by creation time, so "newest first" is ORDER BY id DESC.
CREATE INDEX journal_entries_account_idx  ON journal_entries (account_id, id DESC);
CREATE INDEX journal_entries_transfer_idx ON journal_entries (transfer_id);

-- Rule 1: append-only. The database refuses UPDATE, DELETE and TRUNCATE, whatever the application does.
CREATE FUNCTION forbid_journal_entry_changes() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'journal_entries is append-only: % is not allowed (write a reversal entry instead)', TG_OP
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER journal_entries_no_update_delete
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION forbid_journal_entry_changes();

CREATE TRIGGER journal_entries_no_truncate
    BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_entry_changes();

-- Rule 2: every transfer's entries must sum to zero (credits = debits).
-- DEFERRED: checked at COMMIT, because the debit and credit are inserted one after the other
-- and the transfer is briefly unbalanced in between. If unbalanced at commit, the whole transaction fails.
CREATE FUNCTION check_transfer_entries_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    net bigint;
BEGIN
    SELECT COALESCE(SUM(CASE direction WHEN 'credit' THEN amount ELSE -amount END), 0)
      INTO net
      FROM journal_entries
     WHERE transfer_id = NEW.transfer_id;

    IF net <> 0 THEN
        RAISE EXCEPTION 'unbalanced transfer %: its entries sum to % (must be 0)', NEW.transfer_id, net
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER journal_entries_balanced
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_transfer_entries_balanced();

-- ---------------------------------------------------------------------------
-- Idempotency keys (used from Tue 15 Dec). One row per (client, key).
-- ---------------------------------------------------------------------------
CREATE TABLE idempotency_keys (
    owner           text        NOT NULL,
    key             text        NOT NULL CHECK (length(key) BETWEEN 8 AND 255),
    request_method  text        NOT NULL,
    request_path    text        NOT NULL,
    request_hash    text        NOT NULL,
    status          text        NOT NULL CHECK (status IN ('in_progress', 'completed')),
    response_code   integer,
    response_body   jsonb,
    locked_at       timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (owner, key),
    CONSTRAINT idempotency_completed_has_response CHECK (status <> 'completed' OR response_code IS NOT NULL)
);

CREATE INDEX idempotency_keys_created_idx ON idempotency_keys (created_at);
