# 0009: Record scores after the response, not on the request path

Date: 27 Dec 2026 (done 14 Dec, Gate D2) · Status: accepted · Amends 0006

## Context

Each score read the account's history (one pipeline), predicted, then recorded the transfer (SET NX for replays +
a MULTI/EXEC history update) before answering, all with a 20 ms Redis timeout.

At the Gate D2 check, the first score after >= 5 s of idle failed with 503 every time (5/5), the next one worked.
Traces showed `risk.record` at 28-80 ms while features stayed ~3 ms. Measured directly: the first Redis **write**
after idle took ~28 ms, reads ~2 ms; with the append-only file switched off for a moment, the same write took
2.1-2.6 ms. Redis answers a write only after appending it to the AOF, and on Docker Desktop's virtual disk the
first append after idle is slow. So the first payment after any quiet spell was decided by rules, not the model,
although the model had already decided. The 503's message also blamed "features", which was wrong.

## Decision

- Reads stay on the request path with the 20 ms timeout (no features = no honest score: 503).
- Recording runs as a background task **after the response is sent**, on a separate client with a 500 ms timeout.
- If recording fails, the decision stands: the failure is logged and marked `error.type` on the `risk.record`
  span. Only this transfer is missing from the account's history.
- AOF stays on: switching durability off to hide latency would trade correctness of the history for a dev-box
  number, and a production disk hiccup would hit the same flaw.

## Consequences

- Live: payments after 10-30 s idle were all decided by the model (6/6), 0 ledger fallbacks.
- A retry arriving within the few ms before the first answer is stored is scored again (SET NX still keeps one
  answer and one history entry). The ledger doesn't retry.
- The velocity race between two simultaneous transfers from one account (both read before either records) grows
  by those few ms. It existed before; at scale, an atomic read+record script would close it.
- The `risk.record` span can end after the HTTP response; the ledger's client span is shorter than the
  service's server span. Expected, not a bug.
- Test: a dead write client must still give 200 with a decision (fails against the old inline code).
