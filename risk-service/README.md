# risk-service

Fraud scoring for the payment ledger. Today: features, training and an honest evaluation. Next (22 Dec): the
FastAPI service, cost-based approve/hold/block cut-offs and live features in Redis.

## Train

```bash
pip install -e ".[dev]"
python -m risk_service.train          # reads ../../0-dev-platform/data-generator/output/transfers.csv
```

About 20 seconds on a laptop. Writes `model/model.txt` (LightGBM) and `model/metrics.json`. Training is
deterministic: two runs give byte-identical models.

## Model card (synthetic data, 21 Dec 2026)

**Data:** 165,659 person-to-person transfers over 60 days from the seeded simulator in `0-dev-platform`,
1.18% fraud across 4 scenarios. Synthetic, so it is easier than real fraud: treat the numbers as a check that the
pipeline works and that the features carry the intended signals, not as real-world performance.

**Split by time:** train days 0–41, validation 42–50 (early stopping and choosing cut-offs), test 51–59
(used once, for the numbers below).

| Test period (24,962 transfers, 354 fraud) | Result |
|---|---|
| PR-AUC | **0.94** (a random model: 0.014) |
| Cut-off chosen on validation for 80% precision | on test: **85% precision, 94% recall** (390 flagged) |
| Cut-off chosen on validation for 90% precision | on test: 91% precision, 82% recall |
| Hand-written rules baseline | 45% precision, 73% recall |
| Prediction time | about 0.5 ms per transfer (one row, laptop CPU) |

**Recall by scenario** at the 80%-precision cut-off: mule inbound 98%, odd hour 97%, large new payee 96%,
takeover burst 87%. The takeover misses are the *first* transfer of each burst: recall is 17% for the 1st transfer,
67% for the 2nd and 100% from the 3rd. Before the first transfer there is no velocity to see, so catching it
needs signals outside the payment stream (new device, recent password reset).

**Checks behind those numbers:**
- **No future information in features.** Each transfer's features are computed from transfers strictly before it,
  in one time-ordered replay (`features.py`). A time-travel test rewrites the future and checks the past features
  don't change. The live service will use the same code (no training-serving skew).
- **No simulator secrets.** The generator's account profiles (typical amount, active hours) are not used: the
  model only sees what the ledger sees.
- **Random vs time split:** a random 70/15/15 split scored 0.934, no higher than the time split. Here the features
  carry no leakage and the simulated fraud doesn't drift over time, so the usual inflation didn't appear. On real
  data, where fraud changes, the time split is still the honest choice.
- **Class weighting** (`scale_pos_weight`) gave the same PR-AUC but inflated the scores (mean 0.017 vs a true rate
  of 0.014, worse Brier score). The model is trained unweighted, because the cost-based cut-offs need honest
  probabilities.

**Most useful features (gain):** new payee, amount vs the sender's usual, transfers in the last hour, hour of day,
transfers in the last 5 minutes, distinct senders to the recipient.

## Tests

`pytest -q`: time-travel (no future data), each feature's definition, the time split, threshold selection,
rules, and a guard for a real bug: pandas 3 stores timestamps in microseconds, and converting with `/ 1e9`
silently shrank 60 days into 1.5 hours, making every time window wrong without an error.
