import math
import random

import numpy as np
import pandas as pd
import pytest

from risk_service import rules
from risk_service.features import FEATURE_NAMES, FeatureState, Transfer
from risk_service.train import at_threshold, build_features, threshold_for_precision, time_split

T0 = 1_788_220_800.0      # 2026-09-01T00:00:00Z


def replay(transfers: list[Transfer]) -> list[dict]:
    state, out = FeatureState(), []
    for t in transfers:
        out.append(state.features(t))
        state.update(t)
    return out


def tr(i: int, minutes: float, src="acc_A", dst="acc_B", amount=10_000) -> Transfer:
    return Transfer(f"trf_{i}", T0 + minutes * 60, src, dst, amount)


def random_stream(n: int, seed: int) -> list[Transfer]:
    rng = random.Random(seed)
    accounts = [f"acc_{k}" for k in range(8)]
    ts, out = T0, []
    for i in range(n):
        ts += rng.expovariate(1 / 600)
        src, dst = rng.sample(accounts, 2)
        out.append(Transfer(f"trf_{i}", ts, src, dst, rng.randint(100, 500_000)))
    return out


# ---- no leakage: a transfer's features depend only on transfers before it ----

def test_time_travel_changing_the_future_never_changes_past_features():
    stream = random_stream(400, seed=1)
    original = replay(stream)
    other = random_stream(200, seed=2)                                 # a completely different future
    future_changed = stream[:200] + [Transfer(t.transfer_id + "x", stream[199].ts + 1 + k * 60, t.source,
                                               t.destination, t.amount) for k, t in enumerate(other)]
    assert replay(future_changed)[:200] == original[:200]


def test_a_transfer_never_counts_itself():
    f = replay([tr(1, 0)])[0]
    assert f["src_count_5m"] == f["src_count_24h"] == f["dst_count_24h"] == f["src_history_count"] == 0
    assert f["is_new_payee"] == 1
    assert math.isnan(f["amount_vs_src_median"]) and math.isnan(f["src_hour_share"])


# ---- each feature computes what it claims ----

def test_velocity_windows():
    stream = [tr(1, 0), tr(2, 30), tr(3, 56), tr(4, 58), tr(5, 60)]   # minutes
    f = replay(stream)[-1]
    assert f["src_count_5m"] == 2           # 56 and 58 (within 5 min of 60)
    assert f["src_count_1h"] == 4           # 0 (exactly 60 min ago, inclusive), 30, 56, 58
    assert f["src_amount_1h"] == 40_000
    later = replay(stream + [tr(6, 60 + 24 * 60 + 1)])[-1]
    assert later["src_count_24h"] == 0      # everything older than 24 h dropped
    assert later["src_history_count"] == 5  # but the long-term history remains


def test_new_payee_and_usual_amount():
    f = replay([tr(1, 0, dst="acc_B", amount=1_000), tr(2, 10, dst="acc_B", amount=3_000),
                tr(3, 20, dst="acc_C", amount=20_000)])
    assert f[1]["is_new_payee"] == 0
    assert f[2]["is_new_payee"] == 1
    assert f[2]["amount_vs_src_median"] == 10.0           # 20,000 / median(1,000, 3,000)


def test_mule_recipient_counts_distinct_senders():
    stream = [tr(i, i, src=f"acc_S{i % 5}", dst="acc_MULE") for i in range(12)]
    f = replay(stream)[-1]
    assert f["dst_count_24h"] == 11 and f["dst_distinct_senders_24h"] == 5


def test_hour_share_flags_unusual_hours():
    daytime = [tr(i, i * 24 * 60 + 14 * 60) for i in range(10)]        # 10 days at 14:00
    f = replay(daytime + [tr(99, 10 * 24 * 60 + 3 * 60)])[-1]          # then 03:00
    assert f["hour"] == 3 and f["src_hour_share"] == 0.0
    f = replay(daytime + [tr(99, 10 * 24 * 60 + 15 * 60)])[-1]         # 15:00 is within ±1 h of 14:00
    assert f["src_hour_share"] == 1.0


# ---- the training pipeline ----

def frame(transfers: list[Transfer], fraud: set[int] = frozenset()) -> pd.DataFrame:
    return pd.DataFrame({
        "transfer_id": [t.transfer_id for t in transfers],
        "created_at": [pd.Timestamp(t.ts, unit="s", tz="UTC").isoformat() for t in transfers],
        "source_account_id": [t.source for t in transfers],
        "destination_account_id": [t.destination for t in transfers],
        "amount": [t.amount for t in transfers], "kind": "p2p",
        "is_fraud": [int(i in fraud) for i in range(len(transfers))],
    })


def test_build_features_uses_seconds_whatever_pandas_time_unit():
    # Guards the pandas 3 bug: timestamps are microseconds there, and dividing by 1e9 shrank all time windows.
    df = build_features(frame([tr(1, 0), tr(2, 10)]))
    assert df["ts"].iloc[1] - df["ts"].iloc[0] == pytest.approx(600)
    assert df["src_count_5m"].iloc[1] == 0 and df["src_count_1h"].iloc[1] == 1


def test_build_features_matches_streaming_replay():
    stream = random_stream(300, seed=3)
    df = build_features(frame(stream))
    expected = pd.DataFrame(replay(stream), columns=FEATURE_NAMES)
    pd.testing.assert_frame_equal(df[FEATURE_NAMES].reset_index(drop=True), expected, check_dtype=False)


def test_time_split_is_ordered_and_disjoint():
    stream = [Transfer(f"trf_{d}_{k}", T0 + d * 86400 + k * 3600, "acc_A", "acc_B", 100)
              for d in range(60) for k in range(3)]
    train, valid, test = time_split(build_features(frame(stream)))
    assert (len(train), len(valid), len(test)) == (42 * 3, 9 * 3, 9 * 3)
    assert train["ts"].max() < valid["ts"].min() and valid["ts"].max() < test["ts"].min()


def test_threshold_for_precision_and_report():
    y = np.array([0, 0, 0, 1, 0, 1, 1, 1])
    s = np.array([0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8])
    t = threshold_for_precision(y, s, 0.75)
    assert t == 0.4                                          # flags 5: 4 fraud → precision 0.8, recall 1.0
    assert at_threshold(y, s, t) == {"threshold": 0.4, "flagged": 5, "precision": 0.8, "recall": 1.0}


def test_rules_explain_themselves():
    f = replay([tr(i, i) for i in range(4)])[-1]              # 4th transfer in 4 minutes
    assert [code for code, _ in rules.triggered(f)] == ["velocity_5m_high"]
    assert "3 transfers" in rules.triggered(f)[0][1]
    assert rules.triggered(replay([tr(1, 0)])[0]) == []       # NaN features never trigger a rule
