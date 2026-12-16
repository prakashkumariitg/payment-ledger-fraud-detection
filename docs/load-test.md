# Load test: transfers under load, with and without the risk service (14 Dec 2026)

**Setup.** One laptop runs everything: k6 2.4, the ledger (Java 21, Spring Boot 4.2, Hikari pool 10), Postgres 16 and
Redis 7 in Docker Desktop (WSL2), and the risk service (one uvicorn process). Windows 11, RTX 4050 laptop (16 logical
CPUs). So these are **lower bounds for this machine**; compare runs with each other, not with production.

**Method** (`load/transfers.js`, `scripts/loadtest.py`):
- **Open model:** `constant-arrival-rate` (requests arrive on schedule whatever the latency; no coordinated omission).
  20 s warm-up at half rate, then **60 s measured**. `dropped_iterations > 0` = the rate wasn't delivered.
- 4,000 fresh accounts per run, each funded with ₹1,00,000; random payer → random payee, ₹1–₹500; 5% of requests are
  client retries (same Idempotency-Key). 201 and 422 (insufficient funds) are expected answers.
- **Reconciliation after every run** (`GET /actuator/ledgeraudit`, one snapshot): all invariants (sum of entries = 0,
  posted transfers have exactly one debit/credit pair, non-posted moved nothing, no negative balance or available
  balance), and **new transfer rows = fundings + transfers k6 saw created**. Replays must create nothing.

## Results (60 s measured phase)

| Run | Target | Achieved | p50 | p95 | p99 | Dropped | Risk fallbacks | Books |
|---|---|---|---|---|---|---|---|---|
| with risk | 50/s | 50.0/s | 20.9 ms | 25.7 | **72.7** | 0 | 15 timeouts | ✅ exact |
| with risk | 100/s | 100.0/s | 22.3 | 93.9 | **321** | 4 | 70 timeouts → breaker open 114 | ✅ exact |
| with risk | 200/s | 197.6/s | 20.0 | 848 | **1,580** | 146 | breaker open for 7,118 | ✅ exact |
| with risk | 400/s | 357.6/s | 252 | 2,843 | **3,981** | 2,604 | breaker open for 20,839 | ✅ exact |
| without risk | 50/s | 50.0/s | 17.8 | 21.7 | **25.2** | 0 | (rules) | ✅ exact |
| without risk | 100/s | 100.0/s | 17.4 | 19.8 | **22.9** | 0 | (rules) | ✅ exact |
| without risk | 200/s | 200.0/s | 18.2 | 21.5 | **23.6** | 0 | (rules) | ✅ exact |
| without risk | 400/s | 399.2/s | 22.0 | 186 | **369** | 46 | (rules) | ✅ exact |
| without risk, 10 hot payees | 200/s | 200.0/s | 18.3 | 21.6 | **26.2** | 0 | (rules) | ✅ exact |
| without risk, **1 hot payee** | 200/s | 191.8/s | **1,621** | 3,413 | **4,535** | 495 | (rules) | ✅ exact |

**0 balance mismatches in every run**: up to 30,542 new transfers per run, each one accounted for; 0 errors; replays
never created a row. Raw rows: `load/results/runs.jsonl`.

## Findings

1. **Correctness holds far past saturation.** Even at 400/s with 2,604 dropped iterations and 4 s tails, the books
   balanced and every row reconciled. Overload made the ledger slow, never wrong.
2. **The ledger alone: ~200/s with p99 < 25 ms**; its knee is between 200 and 400/s, where the laptop's CPU is
   saturated (system CPU 83–89%, k6 + JVM + Postgres) and requests start waiting for a pool connection (up to 26).
3. **With the risk service the knee drops to 50–100/s.** At 50/s the risk call costs ~3 ms at p50 and no throughput,
   as predicted (it runs before the transaction: no lock, no connection held), but it adds a tail (p99 25 → 73 ms)
   from calls hitting the 50 ms timeout. From 100/s the single-process risk service can't keep up: timeouts trip the
   breaker, and most decisions fall back to rules.
4. **A step in load trips the breaker.** At the 25 → 50/s step, ~21 timeouts opened it and ~240 transfers in 5 s were
   decided by rules. A "5 consecutive failures" breaker reacts to short transients; a failure-RATE breaker over a
   sliding window would not. Above capacity it also cycles (trial succeeds → closes → flood → opens).
5. **An overloaded risk service slows the ledger even when bypassed** (200/s with risk: breaker open for most of the
   run, yet p95 848 ms vs 21.5 ms without it): shared CPU on one laptop, plus the cycling breaker. On separate
   machines the first part would shrink.
6. **Hot accounts: the cliff is per row.** 10 hot payees (~10/s each) changed nothing; **one** hot payee at ~100/s
   collapsed everything (p50 1.6 s). A row lock is held until commit (which includes the WAL flush), so one row has a
   ceiling; and transfers waiting for that lock hold pool connections, so ALL transfers queue, not just the hot ones.
   Options to explore: does a credit need the destination row locked at all (credits can't make a balance
   negative)? Sub-accounts for merchant-style hot accounts; `lock_timeout` to fail fast instead of draining the pool.
7. **Decision mix differs:** the model held ~29% of this random traffic (new payees), the rules 1–5% (velocity only).
   Holds write no journal entries, so this slightly favours the with-risk runs.
8. **Lead, not a result:** LightGBM limited to one thread (`OMP_NUM_THREADS=1`) at 100/s: p95 93.9 → 30.6 ms, p99
   321 → 163 ms, timeouts 70 → 20, but the breaker still opened once. One run each: needs repeats before any claim.

## Not done / next
- Repeat runs (3×, alternating) for spread; separate machines for k6 and services.
- Risk service capacity: workers/processes, thread settings, then re-test the step.
- The destination-lock question and a `lock_timeout`, re-run the 1-hot-payee case.

## Gate re-run (16 Dec 2026, on the latest code)

The MVP gate was re-run on new code (intents, migration V5, the metrics-export fix). The two headline rates:

| Run | Target | Achieved | p50 | p95 | p99 | Dropped | Risk fallbacks | Books |
|---|---|---|---|---|---|---|---|---|
| with risk | 50/s | 50.0/s | 23.2 ms | 25.0 | **28.6** (14 Dec: 72.7) | 0 | **0** (14 Dec: 15 timeouts) | ✅ exact |
| without risk | 200/s | 200.0/s | 19.8 | 27.0 | **44.5** (14 Dec: 23.6) | 0 | (rules) | ✅ exact |

**What this says:** correctness reproduced exactly: 0 mismatches, every row accounted for. The p99s moved in
*opposite* directions between the two days (with risk: 2.5× better; ledger alone: 1.9× worse), so a single run gives
a point, not a value. Possible causes, none tested: run-to-run noise, other work on the same laptop, a larger
database (~150k transfers from earlier runs), and the metrics-export fix. Until repeats exist, quote ranges: ledger
alone 200/s at p99 24–45 ms; with risk 50/s at p99 29–73 ms.

## Repeats: 3 runs each, fresh database each (16 Dec 2026)

Each run got a brand-new Postgres container, and the risk service a flushed Redis database, so database size can't
differ between runs. The runs alternated (with risk, ledger alone, with risk, …) so slow drift on the laptop hits
both configurations. Ledger jar rebuilt from `ab7424d`.

| Config | Run 1 | Run 2 | Run 3 | **p99 median** | Range | Notes |
|---|---|---|---|---|---|---|
| with risk, 50/s | 28.1 ms | 29.5 | 30.5 | **29.5 ms** | 28.1–30.5 | fallbacks 0 / 1 / 0; p50 ~24 ms |
| ledger alone, 200/s | 23.8 ms | 25.8 | 69.5 | **25.8 ms** | 23.8–69.5 | run 3: max 640 ms, 25 iterations dropped (the target rate wasn't fully delivered) |

All 6 runs: books consistent, every row accounted for, 0 errors.

**What this says:**
- With risk at 50/s, p99 is ~29 ms and stable. The 14 Dec 72.7 ms (15 timeouts) was not reproduced; it was a single
  run on an older code version and a database already holding earlier runs.
- The ledger alone is usually ~24–26 ms, but one run in three had a single ~0.6 s stall that pulled its p99 to
  69.5 ms. So the 16 Dec 44.5 ms was probably the same kind of stall, not the bigger database. Cause not found:
  candidates are a JVM GC pause, a Postgres checkpoint, or Windows itself; next time, run with `-Xlog:gc` and
  Postgres `log_checkpoints=on` to tell them apart.
- Quote the median with the range, never the best run.

