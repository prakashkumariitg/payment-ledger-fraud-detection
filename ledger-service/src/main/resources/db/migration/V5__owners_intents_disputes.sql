-- Who owns an account: the signed-in user's id. Tokens carry the same id, so "is this transfer yours?" is a join.
ALTER TABLE accounts ADD COLUMN owner_id text CHECK (owner_id ~ '^usr_[a-z0-9_]{1,40}$');
CREATE INDEX accounts_owner_idx ON accounts (owner_id) WHERE owner_id IS NOT NULL;

-- Action intents: an action the AI agent ASKED for. Nothing happens until a human confirms it with their own token.
CREATE TABLE action_intents (
    id           text        PRIMARY KEY CHECK (id ~ '^int_[0-9A-HJKMNP-TV-Z]{26}$'),
    owner_id     text        NOT NULL,
    type         text        NOT NULL CHECK (type = 'create_dispute'),
    transfer_id  text        NOT NULL REFERENCES transfers (id),
    reason       text        NOT NULL
                 CHECK (reason IN ('not_recognized', 'duplicate', 'wrong_amount', 'service_not_received', 'other')),
    details      text        CHECK (length(details) <= 1000),
    status       text        NOT NULL DEFAULT 'awaiting_confirmation'
                 CHECK (status IN ('awaiting_confirmation', 'executed', 'cancelled', 'expired', 'failed')),
    summary      text        NOT NULL,                  -- written by the ledger, shown to the human
    dispute_id   text,
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz NOT NULL,
    resolved_at  timestamptz,
    CONSTRAINT intents_executed_has_result CHECK ((status = 'executed') = (dispute_id IS NOT NULL))
);
CREATE INDEX action_intents_owner_idx ON action_intents (owner_id, created_at DESC);

CREATE TABLE disputes (
    id           text        PRIMARY KEY CHECK (id ~ '^dsp_[0-9A-HJKMNP-TV-Z]{26}$'),
    transfer_id  text        NOT NULL REFERENCES transfers (id),
    owner_id     text        NOT NULL,
    reason       text        NOT NULL,
    details      text,
    status       text        NOT NULL DEFAULT 'open'
                 CHECK (status IN ('open', 'under_review', 'resolved_refunded', 'resolved_rejected')),
    intent_id    text        NOT NULL UNIQUE REFERENCES action_intents (id),
    created_at   timestamptz NOT NULL DEFAULT now()
);
-- At most one live dispute per transfer, whatever the application does.
CREATE UNIQUE INDEX disputes_one_open_per_transfer ON disputes (transfer_id) WHERE status IN ('open', 'under_review');
ALTER TABLE action_intents ADD CONSTRAINT action_intents_dispute_fk FOREIGN KEY (dispute_id) REFERENCES disputes (id);
