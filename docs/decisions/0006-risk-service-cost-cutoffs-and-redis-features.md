# 0006 · Risk service: cost-based cut-offs, features in Redis, honest failure

Date: 22 Dec 2026 (built 12 Dec) · Status: accepted

## Context

The model outputs a probability; the ledger needs approve, hold or block within its 50 ms timeout. Live features
need each account's recent history, shared by every service instance and kept across restarts.

## Decision

1. **Cut-offs minimise the total cost of mistakes** on the validation days, with the costs written down (review
   ₹50, honest user waiting ₹20, honest user blocked ₹500, missed fraud = its amount). Result: hold ≥ 0.0035,
   block ≥ 0.93. Cheaper on the test days than a precision-based cut-off (₹60k vs ₹84k) or the rules (₹252k).
2. **History in Redis**, computed by the same feature function as training, with a parity test. Two pipelined
   round trips per request.
3. **The service records each scored transfer itself**, deduplicated by `transfer_id`. The contract first said
   features would come only from the ledger's event stream (January); without any feed until then, live velocity
   would always read zero. Contract wording updated (v0.1.1). Trade-off: attempts the ledger later rejects
   (e.g. insufficient funds) also count; arguably a useful signal, and the event stream replaces this later.
4. **Fail honestly:** Redis unreachable → 503, and the ledger falls back to rules. Never score from empty history.
5. **Reasons from SHAP**, only for hold/block (they cost 20 times the prediction).

## Consequences

- Fixed cut-offs ignore the amount. Amount-aware decisions were tried and did worse until the probabilities are
  calibrated; recorded as a next step.
- Concurrent transfers from one account can undercount velocity by one (read, then write, no lock). Accepted.
- Cost assumptions drive the cut-offs; changing them means re-running `costs.py`, not retraining.
