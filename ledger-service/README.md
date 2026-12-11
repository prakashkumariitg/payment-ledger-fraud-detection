# ledger-service

Java 21 · Spring Boot 4.2 · PostgreSQL 16 · Flyway · JdbcClient · Testcontainers

## What works so far (12 Dec 2026)

- **Double-entry posting:** every transfer writes one DEBIT on the source and one CREDIT on the destination for the
  same amount, inside one database transaction (`PostingService`).
- **Balances are derived from entries:** `balance = credits - debits`. System accounts (e.g. external funding) may go
  negative; user accounts may not (enforced from Mon 14 Dec).
- **The database enforces the rules itself** (`V1__create_ledger_tables.sql`):
  - `journal_entries` is append-only: `UPDATE`, `DELETE` and `TRUNCATE` raise an error.
  - Every transfer's entries must sum to 0, checked by a **deferred** constraint trigger at commit.
    An unbalanced transfer rolls back the whole transaction.
- Money is `bigint` paise; IDs are prefixed ULIDs (`acc_`, `trf_`, `ent_`).

## Tests

7 tests run against a real Postgres (Testcontainers), including:

| Test | Proves |
|---|---|
| `transferWritesOneDebitAndOneCreditThatSumToZero` | Balanced posting |
| `balancesAreDerivedFromEntries` | Balances come from entries; system accounts can be negative |
| `allEntriesInTheLedgerSumToZero` | Global invariant |
| `rejectsInvalidTransfersBeforeWritingAnything` | Validation errors use the contract's codes; nothing moves |
| `databaseRejectsAnUnbalancedTransferAndRollsBackEverything` | Deferred trigger catches bad postings, even if code bypasses the service |
| `databaseForbidsEditingOrDeletingEntries` | Append-only enforced by Postgres |

## Run

Requires Java 21 and Docker (for tests and the local database in `../../0-dev-platform`).

```bash
./mvnw verify                       # build + all tests (starts Postgres in Docker automatically)
java -jar target/ledger-service-0.0.1-SNAPSHOT.jar   # needs: docker compose up -d in 0-dev-platform
curl http://localhost:8080/actuator/health
```

The service runs in UTC by design.

## Next

HTTP endpoints, row locking and insufficient-funds checks (Mon 14), idempotency keys (Tue 15), holds (Fri 18).
