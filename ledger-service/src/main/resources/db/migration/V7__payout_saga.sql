-- Payouts to an outside bank: a saga (ADR 0012). Each step is its own transaction; payouts.state says which step
-- comes NEXT and is updated in the same transaction as that step's money movement, so a crash can't separate them.

INSERT INTO accounts (id, owner_name, currency, type, status) VALUES
    ('acc_00000000000000000000000002', 'Payout clearing', 'INR', 'system', 'active'),  -- money on its way out
    ('acc_00000000000000000000000003', 'Payout fees', 'INR', 'system', 'active');

CREATE TABLE payouts (
    id                  text        PRIMARY KEY CHECK (id ~ '^pay_[0-9A-HJKMNP-TV-Z]{26}$'),  -- also the bank reference
    source_account_id   text        NOT NULL REFERENCES accounts (id),
    bank_account        text        NOT NULL CHECK (length(bank_account) BETWEEN 4 AND 34),
    amount              bigint      NOT NULL CHECK (amount > 0),
    fee                 bigint      NOT NULL CHECK (fee > 0),
    currency            char(3)     NOT NULL CHECK (currency = 'INR'),
    state               text        NOT NULL DEFAULT 'reserving' CHECK (state IN (
                            'reserving', 'awaiting_review', 'charging_fee', 'sending',     -- before the bank has paid
                            'settling',                                                    -- after: only forward
                            'refunding_fee', 'refunding',                                  -- compensating
                            'completed', 'failed')),
    failure_code        text,
    -- Chosen when the payout is created: a repeated reserve step asks the fraud check about the SAME transfer, and
    -- can't insert it twice. No foreign key: the transfer doesn't exist until the step runs.
    reserve_transfer_id text        NOT NULL UNIQUE,
    attempts            int         NOT NULL DEFAULT 0,                  -- failed tries of the current step
    next_attempt_at     timestamptz DEFAULT now(),                       -- also the worker's lease; null when finished
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT payouts_finished_not_scheduled CHECK ((state IN ('completed', 'failed')) = (next_attempt_at IS NULL)),
    CONSTRAINT payouts_failure_has_code CHECK (
        (state IN ('refunding_fee', 'refunding', 'failed')) = (failure_code IS NOT NULL))
);
CREATE INDEX payouts_due ON payouts (next_attempt_at) WHERE next_attempt_at IS NOT NULL;
CREATE INDEX payouts_source_idx ON payouts (source_account_id, id DESC);

-- Which transfer carried out which step. The primary key is the second guard (after the state check) against doing
-- a step twice.
CREATE TABLE payout_steps (
    payout_id   text        NOT NULL REFERENCES payouts (id),
    step        text        NOT NULL CHECK (step IN ('reserve', 'fee', 'settle', 'refund_fee', 'refund')),
    transfer_id text        NOT NULL UNIQUE REFERENCES transfers (id),
    created_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (payout_id, step)
);
