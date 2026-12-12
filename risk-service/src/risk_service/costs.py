"""Choose the approve/hold/block cut-offs by the cost of each mistake:  python -m risk_service.costs

The two cut-offs that minimise total cost on the VALIDATION days are saved to model/thresholds.json. The TEST days
then compare them with the alternatives: approving everything, the rules, yesterday's 80%-precision cut-off, and
amount-aware decisions (which the fixed cut-offs of the API contract can't express).
"""

from __future__ import annotations

import argparse
import json
from dataclasses import asdict, dataclass
from pathlib import Path

import lightgbm as lgb
import numpy as np
import pandas as pd

from risk_service import rules
from risk_service.features import FEATURE_NAMES
from risk_service.train import (
    DEFAULT_DATA,
    MODEL_DIR,
    build_features,
    threshold_for_precision,
    time_split,
)


@dataclass(frozen=True)
class Costs:
    """Rupees per outcome. Assumptions, written down so they can be challenged and changed."""

    review: float = 50.0          # an analyst checks a held transfer (fraud or not)
    hold_friction: float = 20.0   # an honest user waits for the review
    wrong_block: float = 500.0    # an honest user blocked: support call, maybe a lost customer
    # A missed fraud costs its own amount; a blocked fraud costs nothing.


APPROVE, HOLD, BLOCK = 0, 1, 2


def decide(scores: np.ndarray, hold: float, block: float) -> np.ndarray:
    return np.where(scores >= block, BLOCK, np.where(scores >= hold, HOLD, APPROVE))


def total_cost(decisions: np.ndarray, fraud: np.ndarray, rupees: np.ndarray, c: Costs) -> float:
    fraud, honest = fraud == 1, fraud == 0
    return float(rupees[(decisions == APPROVE) & fraud].sum()
                 + c.review * (decisions == HOLD).sum()
                 + c.hold_friction * ((decisions == HOLD) & honest).sum()
                 + c.wrong_block * ((decisions == BLOCK) & honest).sum())


def best_cutoffs(scores: np.ndarray, fraud: np.ndarray, rupees: np.ndarray, c: Costs) -> tuple[float, float]:
    """Grid search over (hold, block) pairs with hold ≤ block. hold == block means "never hold"."""
    grid = np.unique(np.concatenate([np.quantile(scores, np.linspace(0.5, 1, 300)), [1.01]]))
    best = (np.inf, 1.01, 1.01)
    for i, hold in enumerate(grid):
        for block in grid[i:]:
            cost = total_cost(decide(scores, hold, block), fraud, rupees, c)
            if cost < best[0]:
                best = (cost, float(hold), float(block))
    return best[1], best[2]


def amount_aware(scores: np.ndarray, rupees: np.ndarray, c: Costs) -> np.ndarray:
    """Per transfer, the decision with the lowest EXPECTED cost, treating the score as a probability."""
    p = scores
    expected = np.stack([p * rupees,                                    # approve: lose the amount if fraud
                         c.review + (1 - p) * c.hold_friction,          # hold
                         (1 - p) * c.wrong_block])                      # block
    return expected.argmin(axis=0)


def summarise(decisions: np.ndarray, fraud: np.ndarray, rupees: np.ndarray, c: Costs, days: int) -> dict:
    honest = fraud == 0
    return {
        "total_cost_rupees": round(total_cost(decisions, fraud, rupees, c)),
        "fraud_lost_rupees": round(float(rupees[(decisions == APPROVE) & (fraud == 1)].sum())),
        "fraud_stopped": f"{int(((decisions != APPROVE) & (fraud == 1)).sum())}/{int(fraud.sum())}",
        "holds_per_day": round(float((decisions == HOLD).sum()) / days, 1),
        "honest_held": int(((decisions == HOLD) & honest).sum()),
        "honest_blocked": int(((decisions == BLOCK) & honest).sum()),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, default=DEFAULT_DATA)
    parser.add_argument("--model-dir", type=Path, default=MODEL_DIR)
    args = parser.parse_args()
    c = Costs()

    df = build_features(pd.read_csv(args.data))
    _, valid, test = time_split(df[df["kind"] == "p2p"])
    model = lgb.Booster(model_file=str(args.model_dir / "model.txt"))

    def arrays(part: pd.DataFrame) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        return (model.predict(part[FEATURE_NAMES].to_numpy()), part["is_fraud"].to_numpy(),
                part["amount"].to_numpy() / 100)

    s_valid, y_valid, r_valid = arrays(valid)
    s_test, y_test, r_test = arrays(test)
    hold, block = best_cutoffs(s_valid, y_valid, r_valid, c)

    days = 9
    p80 = threshold_for_precision(y_valid, s_valid, 0.8)
    rule_hold = np.array([HOLD if rules.triggered(f) else APPROVE for f in test[FEATURE_NAMES].to_dict("records")])
    report = {
        "costs_rupees": asdict(c),
        "cutoffs_chosen_on_validation": {"hold": round(hold, 4), "block": round(block, 4)},
        "test_period": {
            "approve_everything": summarise(np.zeros_like(y_test), y_test, r_test, c, days),
            "rules_hold_when_triggered": summarise(rule_hold, y_test, r_test, c, days),
            "model_hold_at_80pct_precision_cutoff": summarise(decide(s_test, p80, 1.01), y_test, r_test, c, days),
            "model_cost_based_cutoffs": summarise(decide(s_test, hold, block), y_test, r_test, c, days),
            "model_amount_aware_not_in_contract": summarise(amount_aware(s_test, r_test, c), y_test, r_test, c, days),
        },
    }
    thresholds = {"hold": round(hold, 4), "block": round(block, 4), "chosen_on": "validation days 42-50",
                  "costs_rupees": asdict(c)}
    (args.model_dir / "thresholds.json").write_text(json.dumps(thresholds, indent=2) + "\n", encoding="utf-8")
    (args.model_dir / "costs.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
