# Payment ledger with real-time fraud detection

A double-entry payment ledger where every transfer is scored by a fraud model in under 50 ms
and is **approved, held or blocked**. If the model is slow or down, the ledger falls back to simple rules
instead of stopping payments.

An **AI support agent** works on top of this ledger: it answers questions about payments and prepares disputes,
but can't move money without a human's confirmation. Its code is in
[ai-agent-llm-gateway](https://github.com/prakashkumariitg/ai-agent-llm-gateway).

> Status: **MVP done** (gate passed 15 Dec 2026): every transfer is scored by the model, with a 50 ms timeout, a
> circuit breaker and a rules fallback; load-tested with zero balance mismatches; the AI agent's disputes need a
> human's confirmation, enforced here. Killing the risk service doesn't stop payments.

## Results so far

| What | Result |
|---|---|
| 100 identical requests at once (one Idempotency-Key) | exactly 1 transfer |
| 50 parallel ₹100 transfers from ₹1,000 | exactly 10 succeed, balance ₹0 (without row locks: 13, balance −₹300) |
| 100 opposite transfers at once | 0 deadlocks |
| Fraud model, test period (time split, synthetic data) | PR-AUC 0.94; at a cut-off chosen on validation: 85% precision, 94% recall (rules: 45% / 73%) |
| Cost of fraud decisions, 9 test days | ₹60k with cost-based cut-offs vs ₹2.5 lakh with rules and ₹27 lakh approving everything |
| Risk service latency (HTTP, laptop) | p99 11 ms (inside the service 5.5 ms); ledger timeout 50 ms |
| Risk service killed mid-traffic | every payment still completes (~30 ms, decided by rules); breaker opens after 5 failures, closes by itself when the service is back |
| One payment, traced (Jaeger) | one trace across Java and Python: ledger 39 ms total, risk call 11.5 ms, of which the risk service 7.6 ms (features 2.2, predict 0.4, record 3.2); the first call after startup took 38 of the 50 ms budget |
| End-to-end demo, one command from a clean clone | the model holds a ₹40,000 payment → the AI agent explains it → prepares a dispute → **its own token gets 403 when it tries to confirm** → the human confirms → hold voided, ₹40,000 released, books consistent. [`../0-dev-platform/demo`](../0-dev-platform/demo) |
| Load test (k6, open model, one laptop) | ledger alone: 200/s at p99 23.6 ms; with the risk service the knee drops to 50–100/s (p99 72.7 ms at 50/s); one hot payee at 100/s: p50 1.6 s. **0 balance mismatches in every run** (up to 30,542 transfers reconciled). [`docs/load-test.md`](docs/load-test.md) |

Details: [`ledger-service/README.md`](ledger-service/README.md), [`risk-service/README.md`](risk-service/README.md).

```mermaid
flowchart LR
    clients(["Clients: payment app,<br/>AI agent, k6"]) -->|"HTTP + Idempotency-Key"| api
    subgraph ls ["ledger-service (Java 21, Spring Boot)"]
        api["REST API<br/>idempotent writes"]
        posting["Posting<br/>row locks in sorted order,<br/>holds, reversals"]
        intents["Action intents + disputes<br/>scoped tokens, ownership"]
        decider["Risk decider<br/>50 ms timeout, breaker,<br/>rules fallback"]
        api --> posting
        api --> intents
        posting --> decider
    end
    posting --> pg[("Postgres<br/>append-only journal,<br/>balanced by trigger")]
    intents --> pg
    decider -->|"POST /v1/score<br/>before the DB transaction"| risk["risk-service<br/>(FastAPI + LightGBM)"]
    risk --> redis[("Redis<br/>live features")]
    outbox["Outbox to Kafka, saga<br/>planned"]:::planned
    pg -.- outbox
    classDef planned stroke-dasharray: 5 5,color:#777
```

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
| Risk service: Redis features, cost cut-offs, reasons | ✅ 22 Dec |
| Ledger → risk call with 50 ms timeout and rules fallback | ✅ 23 Dec |
| k6 load test: TPS, p50/p99, zero balance mismatches | ✅ 29 Dec (done 14 Dec) |
| Action intents, disputes, scoped tokens, ownership (minimal, for the demo) | ✅ 30 Dec (done 15 Dec) |
| Outbox → Kafka, saga, chaos tests, drift monitoring | Jan–Feb |

Shared services (Postgres, Redis) come from [`../0-dev-platform`](../0-dev-platform).

## Limitations

- **Synthetic data.** The fraud model (PR-AUC 0.94 on a later time period) was trained and tested on generated
  data with known fraud patterns. It has never seen real fraud; real PR-AUC would be lower.
- **One laptop.** k6, the services and the databases share 16 CPUs, so throughput numbers are lower bounds for
  this machine. Each load-test rate ran once. Next: repeat 3×, and run k6 on another machine.
- **The fraud service is the bottleneck.** One Python process: the knee drops from 200–400/s (ledger alone) to
  50–100/s. The breaker opens after 5 failures in a row, so a short load step trips it. Next: more processes, and
  a failure-rate breaker.
- **Hot accounts.** One payee receiving ~100/s collapses latency for everyone (row lock + pool). Next: test
  whether credits need the payee's lock; add a lock timeout.
- **Auth is partial.** Tokens are checked only on action intents and disputes. Accounts, transfers and balances
  still accept anonymous calls, and the reviewer endpoints don't check `ledger:review`. Tokens are static dev
  tokens ([ADR 0010](docs/decisions/0010-action-intents-scoped-tokens-and-ownership.md)). January.
- **Not built yet:** outbox to Kafka, saga, chaos tests, drift monitoring (January–February).

## Design decisions

Short records of each decision, in my own words, live in [`docs/decisions/`](docs/decisions).
