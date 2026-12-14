# risk-service

Fraud scoring for the payment ledger: a FastAPI service that scores a transfer in about 5 ms with live features
from Redis, and answers **approve / hold / block** with plain-language reasons. Contract:
`contracts/risk-openapi.yaml` in `0-dev-platform`.

## Run

```bash
docker compose up -d              # in 0-dev-platform: Redis
uvicorn risk_service.app:app --port 8090
# or: docker build -t risk-service . && docker run -p 8090:8090 -e RISK_REDIS_URL=redis://host.docker.internal:6379/0 risk-service
```

| Endpoint | Does |
|---|---|
| `POST /v1/score` | features from Redis → LightGBM → decision from the cut-offs; reasons for hold/block |
| `GET /v1/model` | model version, training time, cut-offs |
| `GET /healthz` | 200 only when the model is loaded and Redis answers; otherwise 503 `degraded` |

A takeover burst scored live (₹15,000 to a new recipient each minute):

| Transfer | Decision | Top reasons |
|---|---|---|
| 1st | hold (0.33) | first transfer to this recipient; large amount; first payment seen from this account |
| 3rd | block (0.93) | 2 transfers in the last 5 minutes; first transfer to this recipient |
| 6th | block (0.99) | 5 transfers in the last hour; 5 in the last 5 minutes |

## Decisions by cost

Cut-offs aren't picked for a nice precision number but by what each mistake costs (`costs.py`), assumptions
written down: a review ₹50, an honest user's wait ₹20, an honest user blocked ₹500, a missed fraud its amount.
The pair minimising total cost on the validation days: **hold ≥ 0.0035, block ≥ 0.93**. The hold cut-off is low
because the average fraud (₹7,600) costs 100 times a review. On the test days:

| Strategy (9 days) | Total cost | Fraud lost | Fraud stopped | Holds/day | Honest blocked |
|---|---|---|---|---|---|
| Approve everything | ₹26,96,488 | ₹26,96,488 | 0/354 | 0 | 0 |
| Rules → hold | ₹2,51,729 | ₹2,16,539 | 260/354 | 64 | 0 |
| Model, 80%-precision cut-off | ₹83,523 | ₹62,883 | 333/354 | 43 | 0 |
| **Model, cost-based cut-offs** | **₹60,329** | ₹25,779 | **344/354** | 57 | 3 |
| Model, amount-aware per transfer | ₹62,005 | ₹45,225 | 336/354 | 25 | 6 |

Amount-aware decisions (expected cost per transfer) can't be expressed with the contract's fixed cut-offs, and
here they did *worse*: they trust each score as an exact probability, and the model's very low scores are not
precise enough, so some large frauds were approved. Next step: calibrate on validation (isotonic) and retry.
57 holds a day is also a staffing question: the cut-off must respect review capacity.

## Live features

`store.py` keeps each account's history in Redis (sorted sets for 24-hour windows, a list of the last 50 amounts,
a set of payees, an hour histogram) and computes features with **the same function** as training
(`features.compute`). A parity test feeds 600 random transfers to both and requires identical features; a
deliberately broken Redis version fails it. Each request is one pipelined read on the request path; recording the
transfer (an atomic write) runs **after the response is sent**, on its own connection with a longer timeout.

- **Retries:** the response is stored per `transfer_id` for 24 h; a repeated call gets the same bytes and is
  recorded once. (A retry within the few ms before the first answer is stored is scored again; still recorded once.)
- **Slow writes don't cost the decision** (Gate D2 finding): with Redis's append-only file, the first write after a
  second of idle took ~28 ms on Docker Desktop (reads ~2 ms); recording inline with a 20 ms timeout turned every first
  score after a quiet spell into a 503. A failed recording is now logged and marked on the span; the decision stands.
  ADR [`0009`](../docs/decisions/0009-record-scores-off-the-request-path.md).
- **Redis down (reads fail):** 503 `unavailable`, never a score from empty history (every account would look brand new). The
  ledger then uses its rules fallback (23 Dec).
- **Concurrency:** two transfers from one account scored at the same moment may each miss the other in velocity
  counts by one. Acceptable for a risk estimate; the ledger's balance uses row locks because there it is not.

## Latency

`python scripts/bench.py`: 1,000 sequential requests over HTTP after a warm-up, laptop (Windows, local Redis):

| | p50 | p99 | max |
|---|---|---|---|
| Client round trip | 9.0 ms | **11.0 ms** | 33.8 ms |
| Inside the service | 4.5 ms | 5.5 ms | 9.8 ms |

Inside: Redis read + features 1.1 ms, prediction 0.1 ms, SHAP reasons 1.9 ms (so they're computed only for
hold/block), Redis write about 1 ms. The ledger's timeout is 50 ms.

Image: `python:3.12-slim` + `libgomp1` (LightGBM's OpenMP runtime), runs as `nobody`. Training libraries
(pandas, scikit-learn) are an optional extra, which cut the image from 747 MB to 562 MB.

## Train

```bash
pip install -e ".[dev]"
python -m risk_service.train          # reads ../../0-dev-platform/data-generator/output/transfers.csv
python -m risk_service.costs          # cost-based cut-offs → model/thresholds.json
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

`pytest -q` (Redis tests need `docker compose up -d`; CI runs them with a Redis service and never skips them):
Redis/training parity, the API (contract shapes checked against the OpenAPI file, 400 problems, retries, 503
when Redis is down), cost decisions, reasons, time-travel (no future data), each feature's definition, the time
split, threshold selection, rules, and a guard for a real bug: pandas 3 stores timestamps in microseconds, and converting with `/ 1e9`
silently shrank 60 days into 1.5 hours, making every time window wrong without an error.
