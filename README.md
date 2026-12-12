# Payment ledger with real-time fraud detection

A double-entry payment ledger where every transfer is scored by a fraud model in under 50 ms
and is **approved, held or blocked**. If the model is slow or down, the ledger falls back to simple rules
instead of stopping payments.

> Status: **ledger with holds and idempotency; fraud model trained** (21 Dec 2026). The risk service API comes next.

## Results so far

| What | Result |
|---|---|
| 100 identical requests at once (one Idempotency-Key) | exactly 1 transfer |
| 50 parallel ₹100 transfers from ₹1,000 | exactly 10 succeed, balance ₹0 (without row locks: 13, balance −₹300) |
| 100 opposite transfers at once | 0 deadlocks |
| Fraud model, test period (time split, synthetic data) | PR-AUC 0.94; at a cut-off chosen on validation: 85% precision, 94% recall (rules: 45% / 73%) |

Details: [`ledger-service/README.md`](ledger-service/README.md), [`risk-service/README.md`](risk-service/README.md).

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
| Fraud features, time-based split, LightGBM | ✅ 21 Dec |
| Ledger → risk call with 50 ms timeout and rules fallback | 23 Dec |
| k6 load test: TPS, p50/p99, zero balance mismatches | 29 Dec |
| Outbox → Kafka, saga, chaos tests, drift monitoring | Jan–Feb |

Shared services (Postgres, Redis) come from [`../0-dev-platform`](../0-dev-platform).

## Design decisions

Short records of each decision, in my own words, live in [`docs/decisions/`](docs/decisions).
