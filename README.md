# Payment ledger with real-time fraud detection

A double-entry payment ledger where every transfer is scored by a fraud model in under 50 ms
and is **approved, held or blocked**. If the model is slow or down, the ledger falls back to simple rules
instead of stopping payments.

> Status: **setup** (Dec 2026). Results tables will appear here as each milestone lands.

## Structure

| Folder | Stack | What it does |
|---|---|---|
| `ledger-service/` | Java 21, Spring Boot, Postgres | Accounts, balanced double-entry postings, idempotent transfers, holds, reversals |
| `risk-service/` | Python, FastAPI, LightGBM, Redis | Live features and approve/hold/block decisions with reasons |

## Planned milestones

| Milestone | Planned |
|---|---|
| Schema and balanced postings | 12 Dec |
| Row locking, invariant checker, idempotency keys | 14–15 Dec |
| Holds (pending → post / void / expire), reversals | 18 Dec |
| Fraud features, time-based split, LightGBM | 21–22 Dec |
| Ledger → risk call with 50 ms timeout and rules fallback | 23 Dec |
| k6 load test: TPS, p50/p99, zero balance mismatches | 29 Dec |
| Outbox → Kafka, saga, chaos tests, drift monitoring | Jan–Feb |

Shared services (Postgres, Redis) come from [`../0-dev-platform`](../0-dev-platform).

## Design decisions

Short records of each decision, in my own words, live in [`docs/decisions/`](docs/decisions).
