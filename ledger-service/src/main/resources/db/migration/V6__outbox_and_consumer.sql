-- Transactional outbox: every change of a transfer's state writes one row here IN THE SAME TRANSACTION as the
-- change, so the event exists if and only if the change committed. A relay publishes unpublished rows to Kafka
-- (Redpanda) and then marks them published: delivery is at-least-once, never lost.

CREATE TABLE outbox (
    id           bigserial   PRIMARY KEY,                       -- publish order
    event_id     uuid        NOT NULL DEFAULT gen_random_uuid() UNIQUE,   -- consumers deduplicate on this
    type         text        NOT NULL CHECK (type IN ('transfer.posted', 'transfer.held', 'transfer.blocked',
                                                      'transfer.voided', 'transfer.expired')),
    aggregate_id text        NOT NULL,                          -- the transfer id; also the Kafka message key
    payload      jsonb       NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);

-- The relay's query (WHERE published_at IS NULL ORDER BY id) reads this small index, however big the table gets.
CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
-- Published rows are deleted after a retention period.
CREATE INDEX outbox_published_at ON outbox (published_at) WHERE published_at IS NOT NULL;

-- The example consumer ("account activity"). In production it would be a separate service with its own database;
-- here it's a module of this app with its own tables, and shares no code path with the ledger.
CREATE TABLE consumer_processed_events (
    event_id     uuid        PRIMARY KEY,                       -- one row per event handled: the dedupe key
    processed_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE consumer_account_activity (
    account_id   text        PRIMARY KEY,
    events       bigint      NOT NULL DEFAULT 0,                -- every event that names this account
    credited     bigint      NOT NULL DEFAULT 0,                -- paise received, from transfer.posted only
    debited      bigint      NOT NULL DEFAULT 0,                -- paise sent, from transfer.posted only
    updated_at   timestamptz NOT NULL DEFAULT now()
);
