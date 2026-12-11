# ledger-service

Java 21 · Spring Boot 4.2 · PostgreSQL 16 · Flyway · JdbcClient · Testcontainers

## What works so far (14 Dec 2026)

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
- Not yet: idempotency storage (Tue 15 — the `Idempotency-Key` header is already required), auth, holds, risk
  decisions (every transfer is approved by a placeholder until 23 Dec).

## Tests

15 tests against a real Postgres (Testcontainers):

| Test | Proves |
|---|---|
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

Idempotency keys (Tue 15), entries/transfer listing, holds (Fri 18), risk service integration (Wed 23).
