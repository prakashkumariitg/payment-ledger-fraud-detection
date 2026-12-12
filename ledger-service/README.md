# ledger-service

Java 21 · Spring Boot 4.2 · PostgreSQL 16 · Flyway · JdbcClient · Testcontainers

## What works so far (15 Dec 2026)

- **HTTP API** matching `contracts/ledger-openapi.yaml`: `POST /v1/accounts`, `GET /v1/accounts/{id}`,
  `GET /v1/accounts/{id}/balance`, `POST /v1/transfers`, `GET /v1/transfers/{id}`. snake_case JSON; errors are
  RFC 9457 `application/problem+json` with stable codes (400 malformed request, 404 not found, 422 business rule).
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
- Not yet: auth (the idempotency owner is a placeholder until then), holds, risk decisions (every transfer is
  approved by a placeholder until 23 Dec).

## Tests

26 tests against a real Postgres (Testcontainers):

| Test | Proves |
|---|---|
| `IdempotencyApiTest.hundredSimultaneousDuplicatesProduceExactlyOneTransfer` | 100 identical requests at once → exactly 1 transfer; every 201 is byte-identical, the rest are 409 |
| `IdempotencyApiTest` (5 more) | Byte-identical replay; key reuse rejected; stored 422 replayed even after deposit; 400 doesn't burn the key; accounts too |
| `IdempotencyServiceTest` (5) | Stale `in_progress` takeover after 30 s; 24 h expiry; errors release the key; fingerprint ignores key order; purge |
| `ConcurrencyTest.fiftyParallelTransfersNeverOverdrawTheAccount` | 50 parallel ₹100 transfers from ₹1,000: exactly 10 succeed, balance ends at 0 (without the lock: 13 succeeded, balance −₹300) |
| `ConcurrencyTest.hundredOppositeTransfersAtOnceDoNotDeadlock` | Sorted lock order: 100 A→B / B→A transfers, 0 deadlocks |
| `InvariantCheckerTest` | Detects a negative user balance written behind the service's back; fixed with new entries |
| `ApiTest` (5) | Contract shapes over real HTTP; 400 / 404 / 422 problem responses; decimal amounts and unknown fields rejected |
| `PostingServiceTest` (6) | Balanced posting, derived balances, global sum 0, DB rejects unbalanced postings and edits/deletes |

## Run

Requires Java 21 and Docker (for tests and the local database in `../../0-dev-platform`).

```bash
./mvnw verify                       # build + all tests (starts Postgres in Docker automatically)
java -jar target/ledger-service-0.0.1-SNAPSHOT.jar   # needs: docker compose up -d in 0-dev-platform
curl http://localhost:8080/actuator/health
```

The service runs in UTC by design.

## Next

Entries/transfer listing, holds (Fri 18), risk service integration (Wed 23), auth (January).
