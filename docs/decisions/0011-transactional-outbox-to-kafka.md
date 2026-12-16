# 0011: Transactional outbox to Kafka (Redpanda), with an idempotent consumer

Date: 16 Dec 2026 (planned for week 1 of January, 4-10 Jan) · Status: accepted

## Context

Other services need to hear when a transfer changes state (notifications, analytics, and next the saga). The
obvious code, "commit the transfer, then publish to Kafka", is a **dual write**: a crash between the two loses the
event while the money has moved; publishing first can announce a transfer that then rolls back. A try/catch can't
help, because a crash runs no catch block. A distributed transaction (2PC/XA) across Postgres and Kafka isn't
available (Kafka doesn't take part in XA) and would couple the ledger's availability to the broker's.

## Decision

- **Outbox table, same transaction.** Every change of a transfer's state writes one row to `outbox` in the
  transaction that makes the change: created (posted / held / blocked), posted from held, voided (two paths),
  expired, and reversals.
  - The row is built in SQL from the transfer as committed: `INSERT INTO outbox ... SELECT ... FROM transfers t
    WHERE t.id = :id`. Type = `transfer.` + the new status.
  - A side effect I rely on: that statement can only see the transfer inside the same transaction. Writing the
    event in a separate transaction (mutation-tested) finds no row and fails every posting, instead of silently
    producing events that might not match.
  - Bulk hold expiry writes its events in the same statement (`WITH expired AS (UPDATE ... RETURNING *) INSERT
    INTO outbox ...`).
- **Polling relay, not CDC.** A scheduled job every 100 ms: lock up to 200 unpublished rows in id order (`FOR
  UPDATE SKIP LOCKED`), send them keyed by transfer id, wait for **every** acknowledgement, mark them published,
  commit. Any failure rolls the batch back; the rows are sent again later.
  - Producer: `acks=all`, idempotence on, short timeouts (5 s to block, 10 s to deliver) so a dead broker fails
    fast; the rows wait safely in the outbox.
  - Why polling: about 100 lines I can explain completely, and its cost (up to 100 ms delay, a cheap indexed
    query) is fine at the measured load. Log-based CDC (Debezium) is the answer if delay or database load becomes
    a measured problem; it adds Kafka Connect and replication slots that must be watched or they fill the disk.
- **At-least-once, so consumers deduplicate.** A crash after sending but before COMMIT re-sends the batch. The
  producer's idempotence doesn't help there (the restarted relay is a new producer session).
- **The example consumer** (account activity) proves delivery:
  - One transaction: `INSERT INTO consumer_processed_events (event_id) ON CONFLICT DO NOTHING`; apply the event
    only if that inserted a row. Then the Kafka offset is committed (ack mode RECORD). Database first, offset
    second: a crash in between means a repeat, which is detected; the other order means a loss, which isn't.
  - A failing event is retried every second, forever, not skipped after 10 tries (Spring's default), because
    skipping would silently make the totals wrong.
  - It lives in this app as its own module with its own tables, only to keep the project small. In production it
    would be a separate service with its own database.
- **Ordering.** Kafka orders messages within a partition; the key (transfer id) picks the partition. A transfer's
  events come from transactions serialized by its row lock, so a later event always gets a higher outbox id, and
  one relay publishing in id order keeps each transfer's events in order.
- **Retention:** published rows are deleted after 7 days. The relay's query uses a partial index on unpublished
  rows only, so it stays fast whatever the table's size.

## Proof

- `OutboxEventsTest` (5): every transition writes exactly one event; an event written inside a transaction that
  then rolls back is gone too; every transfer's latest event matches its current status.
- `OutboxKafkaTest` (3, real Redpanda): the consumer's credited minus debited, built only from events, equals the
  ledger's balance from journal entries for every account; each transfer's events arrive in a valid order;
  re-sending EVERY event (the state a crash before marking leaves) changes nothing; payments keep working while the
  broker is paused, and their events arrive after.
- `OutboxRelayTest` (3, stub broker): nothing is marked published without an acknowledgement; one failed or
  unanswered send keeps the whole batch unpublished.
- Mutation checks, each caught: an event forgotten on one path; a consumer that applies duplicates; a relay that
  doesn't wait for acknowledgements; an event written in a separate transaction.
- `scripts/outbox_kill_test.py`: the ledger (and relay) killed hard mid-load, restarted 12 s later: at 100/s, 5,533
  events (10 unpublished at the kill); at 200/s, 10,507 events. Both: every event published and applied exactly
  once, every account's totals equal, books consistent. Neither kill landed between "sent" and "marked", so 0
  duplicates appeared; that case is covered by the re-send test.

## Found on the way

A paused broker container does not make sends fail the way a dead network would: its kernel keeps accepting the
producer's bytes, the producer reports a timeout, and after the pause the broker writes the messages anyway. So a
timeout is not proof of non-delivery, which is exactly why the relay re-sends and consumers deduplicate. It also
means a pause can't test lost messages; that needs a network-fault proxy (Toxiproxy, planned for F2).

## Consequences

- One extra INSERT per state change, inside the money transaction. Measured against the
  pre-outbox build at 200/s, 3 quiet runs each: p99 26.0 vs 23.8 ms, p50 18.4 vs 17.6 ms (`docs/load-test.md`).
- Payments no longer depend on the broker being up; events may arrive up to ~100 ms late, or later during an outage.
- Limitations: two relays could interleave batches and break per-transfer order (scale out by partitioning the work
  by key); a poison message blocks its partition (a dead-letter topic is the next step); the consumer shares the
  ledger's database.
