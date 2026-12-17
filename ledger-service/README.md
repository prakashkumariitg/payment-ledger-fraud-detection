# ledger-service

Java 21 · Spring Boot 4.2 · PostgreSQL 16 · Flyway · JdbcClient · Kafka (Redpanda) · Testcontainers

## What works (MVP, 15 Dec 2026)

- **HTTP API** matching `contracts/ledger-openapi.yaml`: `POST /v1/accounts`, `GET /v1/accounts/{id}`,
  `GET /v1/accounts/{id}/balance`, `POST /v1/transfers`, `GET /v1/transfers`, `GET /v1/transfers/{id}`. snake_case JSON; errors are
  RFC 9457 `application/problem+json` with stable codes (400 malformed request, 404 not found, 422 business rule).
- **Transfer listing:** `GET /v1/transfers?account_id=&status=&limit=&starting_after=`, newest first, sent and
  received. **Keyset paging**: `starting_after` is the last id of the previous page, so a page is
  `WHERE id < :cursor ORDER BY id DESC` on the `(account, id DESC)` indexes. Fast at any depth, and transfers
  arriving mid-paging don't shift pages (ULIDs sort by time, so new ones are always "before" page 1). Fetches
  `limit + 1` rows to set `has_more` without a `COUNT(*)`. Used by the AI agent's `list_transactions` tool.
- **Double-entry posting:** every transfer writes one DEBIT on the source and one CREDIT on the destination for the
  same amount, inside one database transaction (`PostingService`).
- **Concurrency-safe:** both accounts are row-locked (`SELECT ... FOR UPDATE`) **in sorted id order** before the
  balance is read, so parallel transfers can't overdraw an account and opposite transfers can't deadlock.
- **Insufficient funds:** user accounts can't go negative; system accounts (external funding,
  `acc_00000000000000000000000001`, seeded by `V2`) can.
- **The database enforces the rules itself** (`V1__create_ledger_tables.sql`): append-only `journal_entries`
  (trigger), and every transfer's entries must sum to 0 (deferred constraint trigger checked at commit).
- **Invariant checker** (`InvariantChecker`): verifies the books from raw entries — ledger sums to 0, no negative
  user balance, every posted transfer has its debit/credit pair.
- Money is `bigint` paise (decimal amounts are rejected); IDs are prefixed ULIDs (`acc_`, `trf_`, `ent_`).
- **Idempotency keys** (`IdempotencyService`): a retry with the same `Idempotency-Key` replays the stored response
  byte-for-byte (`Idempotent-Replayed: true`) and never moves money twice.
  - Claim with `INSERT ... ON CONFLICT DO NOTHING`: the unique key picks exactly one winner among simultaneous
    duplicates; the rest get a replay or `409 idempotency_request_in_progress`.
  - The work and "mark completed with this response" commit in **one transaction**.
  - Same key + different request → `422 idempotency_key_reused` (SHA-256 fingerprint of method, path, body).
  - Stores successes and business failures (404/422); releases the key on 400s and unexpected errors.
  - Keys stuck `in_progress` > 30 s (crashed request) are taken over; keys expire after 24 h; hourly cleanup.
- **Holds (two-phase transfers, TigerBeetle-style):** a transfer can be `held` (funds reserved, no entries), then
  `POST /v1/transfers/{id}/post` or `/void` (idempotent), or it **expires** after 24 h.
  - `available = posted - pending_debits`; the funds check uses `available`.
  - **Lazy expiry:** pending only counts holds whose expiry is in the future, and post/void check expiry
    themselves, so balances are right even if the expiry job (every minute) is late.
  - Post / void / expiry can't both win: accounts locked in sorted order, then the transfer row, then re-check.
- **Blocked** transfers are recorded with the fraud decision and reasons but move nothing.
- **Reversals** (internal, for disputes/refunds): a new opposite transfer whose entries reference the originals
  (`reverses_entry_id`); the original is untouched; at most once (unique index); needs funds.
- **Fraud check:** `RiskDecider` decides approve / hold / block **before any lock is taken** (the call can take
  up to the timeout; locks must not wait on the network). `ResilientRiskDecider` calls the risk service
  (`RISK_URL`, default `http://localhost:8090`) with a 20 ms connect / 50 ms total timeout and no retries,
  through a hand-written circuit breaker (opens after 5 failures in a row, one trial call after 5 s). Any failure
  (timeout, unreachable, 5xx, garbage, breaker open) falls back to `RulesRiskDecider`: velocity (3+ in 5 min),
  ≥ ₹20,000 to a new payee, ≥ ₹2,00,000. Rules only hold, never block. A 400 from the risk service means OUR
  request was wrong: it falls back too but doesn't count against the breaker. Every fallback is logged (WARN,
  with the reason) and counted: `/actuator/metrics/ledger.risk.fallback?tag=reason:timeout`. The transfer stores
  who decided (`risk.source` = `model` or `rules_fallback`). Deposits from system accounts skip the model.
  ADR: [`0007`](../docs/decisions/0007-risk-call-timeout-breaker-fallback.md).
- **Tracing:** Micrometer Tracing + OpenTelemetry. Server span per request (reads the caller's `traceparent`),
  `risk.decide` (source, decision, fallback reason) and a client span for the risk call. Java's `HttpClient`
  isn't instrumented, so `traceparent` is injected by hand through Micrometer's `Propagator`. Trace ids appear in
  log lines (`[traceId-spanId]`), so a fallback WARN leads straight to its trace. Export with
  `TRACING_EXPORT=true` (Jaeger in `../../0-dev-platform`); sampling 100% (Spring's default is 10%).
  `TracingTest` sends a payment with a known `traceparent` and checks both directions (mutation-checked).
  ADR: [`0008`](../docs/decisions/0008-distributed-tracing.md).
- **Action intents and disputes** (`intent/`): the AI agent proposes a dispute, only a human confirms it.
  - Bearer tokens (dev: static, from `LEDGER_TOKENS`, stored as SHA-256), each acting for one user (`owner_id` on
    accounts) with scopes. 401 then 403, before the request is looked at; the agent's token lacks
    `intents:confirm`.
  - Someone else's intent, dispute or transfer is 404, not 403.
  - Confirm is one transaction: lock the intent row, re-check, open the dispute, void the hold if the payer
    disputes a live hold, mark executed; state changes are also conditional UPDATEs.
  - The summary the human sees is written by the ledger; the model's text is never in it.
  ADR: [`0010`](../docs/decisions/0010-action-intents-scoped-tokens-and-ownership.md).
- **Live audit:** `GET /actuator/ledgeraudit` runs the invariant checks and counts rows in one snapshot
  (used to reconcile every load-test run).
- **Transactional outbox → Kafka** (`outbox/`, `consumer/`, migration `V6`): every state change writes one event in
  its own transaction; a relay (`OUTBOX_RELAY=true`) publishes them to Redpanda (`KAFKA_BOOTSTRAP`, default
  `localhost:19092`, topic `ledger.transfers`), keyed by transfer id, marking rows published only after the broker
  acknowledges; an example consumer (`LEDGER_CONSUMER=true`) keeps per-account activity and ignores duplicates.
  `/actuator/ledgeraudit` reports `outboxEvents` and `outboxUnpublished`.
  ADR: [`0011`](../docs/decisions/0011-transactional-outbox-to-kafka.md).
- **Docker image** (`Dockerfile`, multi-stage, non-root), built in CI and by the end-to-end demo.
- **Not yet:** tokens on accounts, transfers and balances (still anonymous; their idempotency owner is a
  placeholder), `ledger:review` on the reviewer endpoints.

- **Payout saga** (`payout/`, migration `V7`, ADR [`0012`](../docs/decisions/0012-payout-saga.md)): reserve → fee → outside
  bank → settle. Each step and the next state commit together. A definite "no" before the bank pays is compensated in
  reverse order; after it, steps are only retried; an unknown answer is asked again with the same reference.
  `POST /v1/payouts` (202), `GET /v1/payouts/{id}`. Try it with `python ../scripts/fake_bank.py --faults 0.3`.

## Tests

120 tests against a real Postgres (Testcontainers), Redpanda for the outbox, and a fake bank over HTTP:

| Test | Proves |
|---|---|
| `HoldsTest.postAndVoidRacingOnTheSameHoldHaveExactlyOneWinner` | 20 rounds of post vs void at the same instant: exactly one wins every time |
| `HoldsTest.expiredHoldStopsReservingAndCannotBePostedEvenBeforeTheJobRuns` | Lazy expiry: correct before the job runs; the job only tidies status |
| `HoldsTest` (8 more) | Reservation without entries, spending limited to available, post, void, block, reversal rules |
| `HoldsApiTest` (2) | Held lifecycle over HTTP with real risk fields; idempotent post replay; 400/404/422 |
| `IdempotencyApiTest.hundredSimultaneousDuplicatesProduceExactlyOneTransfer` | 100 identical requests at once → exactly 1 transfer; every 201 is byte-identical, the rest are 409 |
| `IdempotencyApiTest` (5 more) | Byte-identical replay; key reuse rejected; stored 422 replayed even after deposit; 400 doesn't burn the key; accounts too |
| `IdempotencyServiceTest` (5) | Stale `in_progress` takeover after 30 s; 24 h expiry; errors release the key; fingerprint ignores key order; purge |
| `ConcurrencyTest.fiftyParallelTransfersNeverOverdrawTheAccount` | 50 parallel ₹100 transfers from ₹1,000: exactly 10 succeed, balance ends at 0 (without the lock: 13 succeeded, balance −₹300) |
| `ConcurrencyTest.hundredOppositeTransfersAtOnceDoNotDeadlock` | Sorted lock order: 100 A→B / B→A transfers, 0 deadlocks |
| `InvariantCheckerTest` | Detects a negative user balance written behind the service's back; fixed with new entries |
| `ApiTest` (5) | Contract shapes over real HTTP; 400 / 404 / 422 problem responses; decimal amounts and unknown fields rejected |
| `TransferListApiTest` (10) | Newest first, both directions, status filter; paging visits every transfer exactly once even when a new one arrives midway; bad `limit`/`status`/cursor/account → 400 |
| `ResilientRiskDeciderTest` (10) | Fault injection with a fake risk service: slow (200 ms) / 500 / 503 / garbage / 400 / down → payment still completes via rules in < 1 s; model hold stored with reasons; request matches the contract; breaker opens then one trial closes it; 400s never open it; rules hold a burst |
| `CircuitBreakerTest` (6) | State machine on a hand-moved clock; "in a row" not "in total"; failed trial reopens; a 400 trial can't leave it stuck; 50 threads at cool-down end get exactly 1 trial |
| `IntentApiTest` (6) | Agent proposes, human confirms, hold voided; agent token 403, no token 401, another user 404; 4 confirms at once → one executes; confirm racing cancel (10 rounds) → state, dispute and hold always agree; expiry |
| `LedgerAuditEndpointTest` | The audit endpoint's counts move with each transfer, and it flags a corrupted book |
| `TracingTest` | A known `traceparent` reaches the server span, and the risk call forwards it |
| `OutboxEventsTest` (5) | Every transition writes exactly one event; an event written in a transaction that then rolls back is gone; each transfer's latest event matches its status |
| `OutboxKafkaTest` (3) | Real Redpanda: consumer totals equal ledger balances; each transfer's events in a valid order; re-sending every event changes nothing; payments work while the broker is paused |
| `OutboxRelayTest` (3) | Nothing marked published without the broker's acknowledgement; one failed or unanswered send keeps the whole batch unpublished |
| `PayoutSagaTest` (34) | Each saga step failed in turn; a crash just before each of the 7 commits; 8 bank faults over real HTTP; outdated and competing workers. After every case: audit clean, clearing zero, the bank paid only completed payouts. 10 mutations of the safety rules, all caught |
| `PayoutApiAndEventsTest` (3) | HTTP in → workers → relay → real Redpanda → HTTP bank; approving a held payout wakes it by event; ordinary transfers can't touch the payout accounts |
| `PostingServiceTest` (6) | Balanced posting, derived balances, global sum 0, DB rejects unbalanced postings and edits/deletes |

## Run

Requires Java 21 and Docker (for tests and the local database in `../../0-dev-platform`).

```bash
./mvnw verify                       # build + all tests (starts Postgres in Docker automatically)
java -jar target/ledger-service-0.0.1-SNAPSHOT.jar   # needs: docker compose up -d in 0-dev-platform
curl http://localhost:8080/actuator/health
python ../scripts/pay.py demo 5     # a few payments; prints status and who decided (model / rules_fallback)
```

The service runs in UTC by design.

## Next

Tokens on every endpoint; entries listing. Later: chaos tests, a calibrated
amount-aware risk decision.
