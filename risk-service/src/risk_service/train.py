"""Train and evaluate the fraud model:  python -m risk_service.train --data <transfers.csv>

- Features: replayed through FeatureState in time order (only the past is visible).
- Split by TIME: train days 0-41, validation days 42-50 (early stopping, choosing cut-offs), test days 51-59
  (touched once, for the reported numbers).
- Reports PR-AUC, recall at fixed precision, per-scenario recall, the rules baseline, a random-split comparison
  (to measure leakage) and a class-weighted variant (to show what weighting does to the probabilities).
"""

from __future__ import annotations

import argparse
import json
import time
from datetime import UTC, datetime
from pathlib import Path

import lightgbm as lgb
import numpy as np
import pandas as pd
from sklearn.metrics import (
    average_precision_score,
    brier_score_loss,
    precision_recall_curve,
    roc_auc_score,
)

from risk_service import rules
from risk_service.features import FEATURE_NAMES, FeatureState, Transfer

DEFAULT_DATA = Path(__file__).resolve().parents[4] / "0-dev-platform" / "data-generator" / "output" / "transfers.csv"
MODEL_DIR = Path(__file__).resolve().parents[2] / "model"
TRAIN_DAYS, VALID_DAYS = 42, 9           # remaining days are the test period
SEED = 42

PARAMS = {
    "objective": "binary",
    "learning_rate": 0.05,
    "num_leaves": 31,
    "min_child_samples": 50,
    "feature_fraction": 0.9,
    "bagging_fraction": 0.8,
    "bagging_freq": 1,
    "lambda_l2": 1.0,
    "metric": "average_precision",
    "verbose": -1,
    "seed": SEED,
    "deterministic": True,
    "num_threads": 4,
}


def build_features(transfers: pd.DataFrame) -> pd.DataFrame:
    """One row per transfer, computed by replaying the stream in time order."""
    transfers = transfers.sort_values(["created_at", "transfer_id"], kind="stable")
    # Seconds since the epoch. Not .astype("int64") / 1e9: pandas 3 stores microseconds, not nanoseconds, and that
    # silently shrank 60 days into 1.5 hours (every time window wrong, no error).
    created = pd.to_datetime(transfers["created_at"], utc=True, format="ISO8601")
    ts = (created - pd.Timestamp(0, tz="UTC")).dt.total_seconds()
    state, rows = FeatureState(), []
    for tid, t, src, dst, amount in zip(transfers["transfer_id"], ts, transfers["source_account_id"],
                                         transfers["destination_account_id"], transfers["amount"], strict=True):
        transfer = Transfer(tid, float(t), src, dst, int(amount))
        rows.append(state.features(transfer))     # BEFORE update: never sees itself or the future
        state.update(transfer)
    features = pd.DataFrame(rows, index=transfers.index, columns=FEATURE_NAMES)
    return transfers.join(features).assign(ts=ts)


def time_split(df: pd.DataFrame) -> tuple[pd.DataFrame, pd.DataFrame, pd.DataFrame]:
    day = ((df["ts"] - df["ts"].min()) // 86400).astype(int)
    return (df[day < TRAIN_DAYS], df[(day >= TRAIN_DAYS) & (day < TRAIN_DAYS + VALID_DAYS)],
            df[day >= TRAIN_DAYS + VALID_DAYS])


def random_split(df: pd.DataFrame) -> tuple[pd.DataFrame, pd.DataFrame, pd.DataFrame]:
    shuffled = df.sample(frac=1.0, random_state=SEED)
    a, b = int(len(df) * 0.7), int(len(df) * 0.85)
    return shuffled.iloc[:a], shuffled.iloc[a:b], shuffled.iloc[b:]


def fit(train: pd.DataFrame, valid: pd.DataFrame, **extra) -> lgb.Booster:
    return lgb.train(
        {**PARAMS, **extra},
        lgb.Dataset(train[FEATURE_NAMES], train["is_fraud"]),
        num_boost_round=2000,
        valid_sets=[lgb.Dataset(valid[FEATURE_NAMES], valid["is_fraud"])],
        callbacks=[lgb.early_stopping(100, verbose=False)],
    )


def threshold_for_precision(y: np.ndarray, scores: np.ndarray, precision: float) -> float:
    """Lowest score cut-off whose precision on (y, scores) reaches `precision`: maximum recall at that precision."""
    p, _, t = precision_recall_curve(y, scores)
    ok = np.where(p[:-1] >= precision)[0]
    return float(t[ok[0]]) if len(ok) else 1.0


def at_threshold(y: np.ndarray, scores: np.ndarray, threshold: float) -> dict:
    flagged = scores >= threshold
    tp = int((flagged & (y == 1)).sum())
    return {"threshold": round(threshold, 4), "flagged": int(flagged.sum()),
            "precision": round(tp / max(int(flagged.sum()), 1), 4), "recall": round(tp / max(int(y.sum()), 1), 4)}


def best_recall_at_precision(y: np.ndarray, scores: np.ndarray, precision: float) -> float:
    p, r, _ = precision_recall_curve(y, scores)
    ok = r[p >= precision]
    return round(float(ok.max()) if len(ok) else 0.0, 4)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, default=DEFAULT_DATA)
    parser.add_argument("--out", type=Path, default=MODEL_DIR)
    args = parser.parse_args()

    started = time.monotonic()
    raw = pd.read_csv(args.data)
    df = build_features(raw)
    df = df[df["kind"] == "p2p"]                  # deposits feed the history but aren't scored
    feature_s = time.monotonic() - started
    train, valid, test = time_split(df)
    y_valid, y_test = valid["is_fraud"].to_numpy(), test["is_fraud"].to_numpy()

    model = fit(train, valid)
    s_valid, s_test = model.predict(valid[FEATURE_NAMES]), model.predict(test[FEATURE_NAMES])

    # Cut-offs chosen on VALIDATION, then applied unchanged to the test period (an honest estimate).
    operating = {}
    for target in (0.8, 0.9):
        t = threshold_for_precision(y_valid, s_valid, target)
        operating[f"precision_{int(target * 100)}_cutoff_from_validation"] = at_threshold(y_test, s_test, t)
    cutoff = operating["precision_80_cutoff_from_validation"]["threshold"]
    flagged = s_test >= cutoff
    per_scenario = {
        name: {"fraud_in_test": len(g), "recall": round(float(flagged[test.index.get_indexer(g.index)].mean()), 4)}
        for name, g in test[test["is_fraud"] == 1].groupby("fraud_scenario")
    }

    rule_flags = np.array([bool(rules.triggered(row)) for row in test[FEATURE_NAMES].to_dict("records")])
    tp = int((rule_flags & (y_test == 1)).sum())
    rules_baseline = {"flagged": int(rule_flags.sum()), "precision": round(tp / max(int(rule_flags.sum()), 1), 4),
                      "recall": round(tp / int(y_test.sum()), 4)}

    r_train, r_valid, r_test = random_split(df)
    r_model = fit(r_train, r_valid)
    random_split_pr_auc = average_precision_score(r_test["is_fraud"], r_model.predict(r_test[FEATURE_NAMES]))

    weighted = fit(train, valid, scale_pos_weight=float((train["is_fraud"] == 0).sum() / train["is_fraud"].sum()))
    s_weighted = weighted.predict(test[FEATURE_NAMES])

    one = test[FEATURE_NAMES].iloc[[0]]
    t0 = time.perf_counter()
    for _ in range(1000):
        model.predict(one)
    predict_ms = (time.perf_counter() - t0) * 1000 / 1000      # total ms / 1000 calls

    metrics = {
        "model_version": f"lgbm-{datetime.now(UTC):%Y-%m-%d}",
        "trained_at": datetime.now(UTC).isoformat(timespec="seconds"),
        "data": {"rows_scored": len(df), "fraud_rate": round(float(df["is_fraud"].mean()), 4),
                 "train": [len(train), int(train["is_fraud"].sum())], "valid": [len(valid), int(y_valid.sum())],
                 "test": [len(test), int(y_test.sum())], "split": "time: days 0-41 / 42-50 / 51-59"},
        "trees": model.best_iteration,
        "test": {
            "pr_auc": round(average_precision_score(y_test, s_test), 4),
            "pr_auc_random_model": round(float(y_test.mean()), 4),
            "roc_auc": round(roc_auc_score(y_test, s_test), 4),
            "best_recall_at_precision_80": best_recall_at_precision(y_test, s_test, 0.8),
            "best_recall_at_precision_90": best_recall_at_precision(y_test, s_test, 0.9),
            **operating,
            "per_scenario_recall_at_precision_80_cutoff": per_scenario,
            "brier": round(brier_score_loss(y_test, s_test), 5),
            "mean_score_vs_fraud_rate": [round(float(s_test.mean()), 4), round(float(y_test.mean()), 4)],
        },
        "rules_baseline_test": rules_baseline,
        "leakage_check_random_split_pr_auc": round(random_split_pr_auc, 4),
        "class_weighted_variant_test": {
            "pr_auc": round(average_precision_score(y_test, s_weighted), 4),
            "brier": round(brier_score_loss(y_test, s_weighted), 5),
            "mean_score_vs_fraud_rate": [round(float(s_weighted.mean()), 4), round(float(y_test.mean()), 4)],
        },
        "feature_importance_gain": {k: round(float(v), 1) for k, v in sorted(
            zip(FEATURE_NAMES, model.feature_importance("gain"), strict=True), key=lambda kv: -kv[1])},
        "timing": {"feature_replay_s": round(feature_s, 1), "predict_one_row_ms": round(predict_ms, 3)},
    }
    args.out.mkdir(parents=True, exist_ok=True)
    model.save_model(str(args.out / "model.txt"), num_iteration=model.best_iteration)
    (args.out / "metrics.json").write_text(json.dumps(metrics, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(metrics, indent=2))


if __name__ == "__main__":
    main()
