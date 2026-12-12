# 0005 · Fraud features from the transfer stream, evaluated on a time split

Date: 21 Dec 2026 (built 12 Dec) · Status: accepted

## Context

Fraud models often look excellent offline and fail in production. Two usual causes are features that use
information not available when the transfer is scored, and evaluation that mixes past and future.

## Decision

- **Features come only from the transfer stream**, the data the ledger has live: who sent how much to whom, and
  when. They are computed by one class (`FeatureState`) that sees transfers in time order and scores each one
  before adding it to the history. Training replays history through it; the live service will use the same
  class, so features are computed the same way in both (no training-serving skew).
- **The simulator's account profiles are not used.** Production wouldn't have them.
- **Split by time:** train on days 0–41, validate on 42–50, test once on 51–59. Choices such as early stopping
  and the decision cut-offs are made on validation only.
- **Metrics for rare events:** PR-AUC, recall at a fixed precision (the cut-off chosen on validation) and recall
  per fraud scenario. Never accuracy.
- **No class weighting**, so the scores stay usable as probabilities for cost-based cut-offs.

## Consequences

- The first transfer of an account takeover is mostly missed (17% recall): no stream feature exists yet. Fixing
  that needs device and login signals, which this project doesn't model.
- Live features need per-account state (last 24 h, recent amounts, payees). On 22 Dec it moves to Redis so several
  service instances can share it.
- Features are recomputed by a slow-ish Python replay (12 s for 184k transfers). Fine for training here; a real
  pipeline would compute them in a stream processor.
