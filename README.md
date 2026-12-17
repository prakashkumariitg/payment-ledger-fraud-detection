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

| What I tested | What happened | How, and the catch |
|---|---|---|
| The same payment request sent 100 times at once, one Idempotency-Key | **1 transfer** created | a retry can never pay twice; Postgres test in CI |
| 50 payments of ₹100 at once from an account holding ₹1,000 | **exactly 10 succeed**, balance ends at ₹0 | without row locks the same test lets 13 through and the balance ends at −₹300 |
| 100 payments at once in opposite directions (A→B and B→A) | **0 deadlocks** | every transaction locks accounts in the same (sorted) order |
| Fraud model on days it never saw (trained on days 0–41, tested on 51–59) | **PR-AUC 0.94** (random guessing: 0.01); 85% precision at 94% recall | **synthetic data** with known fraud patterns, so real numbers would be lower; hand-written rules: 45% / 73% |
| What the fraud decisions cost over those 9 test days | **₹60k** with cut-offs chosen by cost | rules: ₹2.5 lakh; approving everything: ₹27 lakh; costs are my written assumptions (a review ₹50, a missed fraud its amount) |
| Fraud check latency, laptop | **p99 11 ms** over HTTP (5.5 ms inside the service) | the ledger waits at most 50 ms, then decides by rules |
| Fraud service killed while payments flow | **every payment still completes** (~30 ms, decided by rules) | after 5 failures in a row the ledger stops calling it; it starts again by itself when the service is back |
| One payment, traced through Java and Python | **33 ms** in the ledger (median of 6), of which 9 ms the fraud call | the first call after startup used 38 of the 50 ms budget (cold start) |
| Load: the ledger alone | **400 payments/s, p99 median 35.9 ms** (range 31.1–99.1); 200/s: 23.8 ms (22.2–23.8); 3 runs each, quiet machine | one laptop runs everything; fraud check off; 60 s each, fresh database each. An earlier 400/s run gave 369 ms while another program shared the CPU |
| Load: with the fraud model | slows down between **100 and 200 payments/s** (p99 median at 50/s: 27.2 ms, range 25.4–28.8; at 100/s: 72 ms, 72.0–78.8; at 100/s with the model on one thread **27.0 ms**, 26.9–27.1; 3 runs each) | the single Python fraud process is the bottleneck, not the ledger; LightGBM's default of one thread per core contends with everything else on the laptop |
| Load: half of all payments to one payee | median **1.8 s** for everyone | the payee's row lock allows one payment at a time, and waiting payments hold DB connections; 10 busy payees: no effect |
| After every load run | **0 balance mismatches** (up to 30,542 payments checked per run) | invariant checks + "rows created = payments the test saw succeed" ([`docs/load-test.md`](docs/load-test.md)) |
| Ledger killed hard mid-load (the outbox relay runs inside it), restarted 12 s later | **0 events lost**: 10,507 events at 200/s, each published and applied once by the consumer; its totals equal the ledger's balances for every account | events are written in the payment's own transaction; delivery is at-least-once, so the consumer deduplicates on event id ([ADR 0011](docs/decisions/0011-transactional-outbox-to-kafka.md)) |
| Payouts to an outside bank (saga): ledger killed hard 3 times mid-run, bank misbehaving on 30% of requests | 300 payouts: **the bank paid exactly the 230 completed ones, once each**; the 70 failed ones got every paisa back; 0 wrong balances | 78 bank answers were lost *after* the bank had acted: the saga asks again with the same reference and never guesses ([`scripts/payout_kill_test.py`](scripts/payout_kill_test.py)) |
| End-to-end demo from a fresh clone, one command | **9/9 checks pass**; the AI agent's own attempt to confirm gets **403** | the fraud model holds ₹40,000 → agent explains → human confirms → hold cancelled, money back ([`../0-dev-platform/demo`](../0-dev-platform/demo)) |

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
    pg -->|"outbox rows, same transaction"| relay["Outbox relay<br/>polls, waits for acks"]
    relay -->|"key = transfer id"| kafka[("Redpanda<br/>ledger.transfers")]
    kafka --> consumer["Example consumer<br/>dedupes on event id"]
    saga["Payout saga<br/>state saved with each step,<br/>compensates or retries"]
    saga --> posting
    kafka -->|"hold resolved: wake up"| saga
    saga -->|"same reference every time"| bank["Outside bank<br/>(fake, over HTTP)"]
```

## Structure

| Folder | Stack | What it does |
|---|---|---|
| `ledger-service/` | Java 21, Spring Boot, Postgres, Kafka | Accounts, balanced double-entry postings, idempotent transfers, holds, reversals, outbox events, payout saga |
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
| Outbox → Kafka (Redpanda), idempotent consumer | ✅ 4–10 Jan (done 16 Dec) |
| Payout saga with compensation, crash-tested | ✅ 25–31 Jan (done 18 Dec) |
| Chaos tests, drift monitoring | Feb |

Shared services (Postgres, Redis, Redpanda) come from [`../0-dev-platform`](../0-dev-platform).

## Limitations

- **Synthetic data.** The fraud model (PR-AUC 0.94 on a later time period) was trained and tested on generated
  data with known fraud patterns. It has never seen real fraud; real PR-AUC would be lower.
- **One laptop.** k6, the services and the databases share 16 CPUs, so throughput numbers are lower bounds for
  this machine. Every configuration ran 3× on fresh databases with a quiet-machine check
  ([`scripts/machine_watch.py`](scripts/machine_watch.py), 17 Dec); medians are quoted with ranges. Earlier
  numbers taken while other work shared the CPU were replaced. Next: run k6 on another machine.
- **The fraud service is the bottleneck.** One Python process: the knee drops from 200–400/s (ledger alone) to
  100–200/s. The breaker opens after 5 failures in a row, so a short load step trips it. Next: more processes, and
  a failure-rate breaker.
- **Hot accounts.** One payee receiving ~100/s collapses latency for everyone (row lock + pool). Next: test
  whether credits need the payee's lock; add a lock timeout.
- **Auth is partial.** Tokens are checked only on action intents and disputes. Accounts, transfers and balances
  still accept anonymous calls, and the reviewer endpoints don't check `ledger:review`. Tokens are static dev
  tokens ([ADR 0010](docs/decisions/0010-action-intents-scoped-tokens-and-ownership.md)). January.
- **Outbox limits.** Delivery is at-least-once (consumers must deduplicate); events can be up to ~100 ms late, more
  during a broker outage; per-transfer order assumes one relay; a poison message would block its partition (no
  dead-letter topic yet); the example consumer shares the ledger's database.
- **Payout limits.** The bank is a fake I wrote; the saga relies on its contract (one payment per reference, same
  answer on repeats) and has no reconciliation against a bank statement. Four workers wait out 2 s timeouts, so a bad
  bank slows every payout. A payout stuck at "unknown" only logs a warning; there is no operator tool.
- **Not built yet:** chaos tests, drift monitoring (February).

## Design decisions

Short records of each decision, in my own words, live in [`docs/decisions/`](docs/decisions).
