# 0007: Ledger → risk service: 50 ms timeout, circuit breaker, rules fallback

Date: 23 Dec 2026 · Status: accepted

## Context

Every transfer needs a fraud decision before money moves. The risk service is a separate process (Python,
Redis) and will sometimes be slow or down. Payments must not stop, or slow down much, because of it.

## Decision

- **Call it before any lock**, with a 20 ms connect timeout and a 50 ms total timeout. The service's own p99 is
  ~11 ms over HTTP, so 50 ms leaves room for noise but caps the damage. **No retries**: a retry doubles the wait
  exactly when the service is struggling.
- **Fail to rules, not open or closed.** Failing open (approve everything) gives fraudsters a window whenever the
  service is down, and an attacker could cause that on purpose. Failing closed (reject everything) turns a
  fraud-service outage into a payments outage. Rules on the ledger's own data (velocity, large amount to a new
  payee, very large amount) keep most of the protection (rules caught 73% of fraud on the test days vs the
  model's 94%). Rules **only hold**: they're imprecise, and a hold can be corrected by a human; a wrong block is
  expensive.
- **Hand-written circuit breaker:** 5 failures in a row → OPEN for 5 s (no calls, straight to rules) → HALF_OPEN:
  exactly one trial call (an atomic claim, tested with 50 threads) → success closes, failure reopens. A 400 is
  our bug, not the service's sickness: it doesn't count, but it frees the trial slot so the breaker can't get
  stuck. ~100 lines I can explain line by line; at work I'd use Resilience4j.
- **Observable:** every fallback is a WARN log with the reason and a Micrometer counter
  `ledger.risk.fallback{reason}`; breaker transitions are logged; the transfer stores `risk.source`
  (`model` / `rules_fallback`), so later analysis can separate the two.
- **Transfer id before the call**, sent to the risk service, which keys its retry deduplication on it.
- **Warm-up on startup:** one `GET /healthz` when the app is ready. In tests the JVM's first HTTP call took more
  than 50 ms (class loading, JIT, new connection), so a fresh ledger scored its first transfers with rules.
- **Deposits from system accounts skip the model**: it was trained on person-to-person payments only.

## Consequences

- An outage costs fraud detection quality, not availability. That trade-off is visible in the metric.
- Rules hold more honest payments than the model (317 vs 57 honest holds on the test days, at the 80% precision
  cut-off), so a long outage means more support work.
- The fake-server tests use real timeouts (a 200 ms sleep vs a 50 ms timeout); fine locally and in CI, but the
  only timing-sensitive tests in the suite. The breaker tests use a hand-moved clock and are not.
- Seen in the demo: payments between brand-new accounts at 05:00 UTC score 0.0042, just above the cost-based
  hold cut-off (0.0035), so the model holds them. In the synthetic data new account + new payee + odd hour is
  the fraud pattern. Not changed: the cut-off is the cost model's choice; it's a talking point.
