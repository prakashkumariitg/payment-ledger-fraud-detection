"""The live service: Redis features match training, the API follows the contract, failures are honest.

Needs Redis (docker compose in 0-dev-platform); uses database 15 and flushes it. Skipped when Redis isn't running,
unless REQUIRE_REDIS=1 (set in CI, so CI can't silently skip them).
"""

import json
import math
import os
import random
import time
from pathlib import Path

import numpy as np
import pytest
import redis
import yaml
from fastapi.testclient import TestClient
from jsonschema import Draft202012Validator
from referencing import Registry, Resource
from referencing.jsonschema import DRAFT202012

from risk_service import costs, explain
from risk_service.app import create_app, redis_from_url
from risk_service.features import FeatureState, Transfer
from risk_service.store import RedisFeatureState

URL = os.getenv("RISK_TEST_REDIS_URL", "redis://localhost:6379/15")
MODEL_DIR = Path(__file__).resolve().parents[1] / "model"
CONTRACT = Path(os.getenv("RISK_CONTRACT",
                          Path(__file__).resolve().parents[3] / "0-dev-platform" / "contracts" / "risk-openapi.yaml"))
T0 = 1_788_220_800.0


def _redis() -> redis.Redis | None:
    try:
        client = redis.Redis.from_url(URL)
        client.ping()
        return client
    except redis.RedisError:
        return None


@pytest.fixture
def r():
    client = _redis()
    if client is None:
        if os.getenv("REQUIRE_REDIS") == "1":
            pytest.fail(f"Redis required but not reachable at {URL}")
        pytest.skip("Redis not running (docker compose up -d in 0-dev-platform)")
    client.flushdb()
    yield client
    client.flushdb()


def aid(n: int) -> str:
    return f"acc_01JFA{n:021d}"


def tid(n: int) -> str:
    return f"trf_01JFA{n:021d}"


def random_stream(n: int, seed: int) -> list[Transfer]:
    rng = random.Random(seed)
    ts, out = T0, []
    for i in range(n):
        ts += rng.expovariate(1 / 400)
        src, dst = rng.sample(range(1, 9), 2)
        out.append(Transfer(tid(i), ts, aid(src), aid(dst), rng.randint(100, 900_000)))
    return out


def same(a: dict, b: dict) -> bool:
    return a.keys() == b.keys() and all(
        (math.isnan(a[k]) and math.isnan(b[k])) if isinstance(a[k], float) and math.isnan(a[k]) else a[k] == b[k]
        for k in a)


# ---- no training-serving skew ----

def test_redis_features_match_training_features_exactly(r):
    memory, live = FeatureState(), RedisFeatureState(r)
    for t in random_stream(600, seed=7):
        f_memory, f_live = memory.features(t), live.features(t)
        assert same(f_memory, f_live), (t, f_memory, f_live)
        memory.update(t)
        live.update(t)


# ---- the API ----

@pytest.fixture
def client(r):
    with TestClient(create_app(MODEL_DIR, redis_client=r)) as c:
        yield c


def body(n: int, src=1, dst=2, amount=12_550, minutes=0.0) -> dict:
    return {"transfer_id": tid(n), "source_account_id": aid(src), "destination_account_id": aid(dst),
            "amount": amount, "currency": "INR",
            "requested_at": f"2026-12-11T10:{int(minutes):02d}:{int(minutes % 1 * 60):02d}Z"}


def test_score_returns_a_decision_with_the_contracts_shape(client):
    response = client.post("/v1/score", json=body(1))
    assert response.status_code == 200
    data = response.json()
    assert data.keys() == {"transfer_id", "decision", "score", "reasons", "model_version", "scored_in_ms"}
    assert data["decision"] in {"approve", "hold", "block"} and 0 <= data["score"] <= 1


def test_a_takeover_burst_gets_held_with_a_velocity_reason(client):
    decisions = [client.post("/v1/score", json=body(i, src=1, dst=10 + i, amount=1_500_000, minutes=i * 0.5)).json()
                 for i in range(6)]
    later = decisions[-1]
    assert later["decision"] in {"hold", "block"}
    codes = [reason["code"] for reason in later["reasons"]]
    assert any(code.startswith("velocity") or code == "many_payees_24h" for code in codes), later
    assert decisions[-1]["score"] > decisions[0]["score"]


def test_a_retry_gets_the_same_answer_and_is_recorded_once(client, r):
    first = client.post("/v1/score", json=body(1))
    again = client.post("/v1/score", json=body(1))
    assert again.content == first.content                  # byte-identical, including scored_in_ms
    assert int(r.get(f"rf:hist:{aid(1)}")) == 1


@pytest.mark.parametrize("change", [{"amount": 0}, {"amount": "100"}, {"amount": 1.5}, {"currency": "USD"},
                                    {"transfer_id": "trf_123"}, {"extra": True}, {"requested_at": "yesterday"}])
def test_invalid_requests_are_400_problems(client, change):
    response = client.post("/v1/score", json={**body(1), **change})
    assert response.status_code == 400
    assert response.headers["content-type"].startswith("application/problem+json")
    assert response.json()["code"] == "validation_error"


def test_model_info_reports_the_cost_based_cutoffs(client):
    info = client.get("/v1/model").json()
    saved = json.loads((MODEL_DIR / "thresholds.json").read_text(encoding="utf-8"))
    assert info["thresholds"] == {"hold": saved["hold"], "block": saved["block"]}
    assert client.get("/healthz").json() == {"status": "ok", "model_loaded": True, "redis": "ok"}


def test_redis_down_means_a_fast_503_not_a_score_from_empty_history():
    dead = redis_from_url("redis://127.0.0.1:1/0")        # the app's own client settings
    with TestClient(create_app(MODEL_DIR, redis_client=dead)) as c:
        started = time.perf_counter()
        response = c.post("/v1/score", json=body(1))
        assert response.status_code == 503 and response.json()["code"] == "unavailable"
        # Guard: a client with retries (e.g. Redis(host=, port=) defaults) would take ~5 s here; the ledger gives
        # up after 50 ms anyway, and threads stuck here would pile up. Answer at once.
        assert time.perf_counter() - started < 0.5
        health = c.get("/healthz")
        assert health.status_code == 503 and health.json()["redis"] == "down"


def test_a_failed_write_never_costs_the_decision(r):
    """Gate D2 finding: Redis WRITES can be slow (append-only file; ~28 ms for the first write after idle on
    Docker Desktop) while reads are fast. Recording runs after the response, so a write that fails or times out
    must not turn a computed decision into a 503 (the ledger would then use its rules instead of the model)."""
    dead_writes = redis_from_url("redis://127.0.0.1:1/0")
    with TestClient(create_app(MODEL_DIR, redis_client=r, write_client=dead_writes)) as c:
        response = c.post("/v1/score", json=body(1))
    assert response.status_code == 200
    assert response.json()["decision"] in {"approve", "hold", "block"}
    assert r.get(f"rf:hist:{aid(1)}") is None               # not recorded, and that's all that was lost


@pytest.mark.skipif(not CONTRACT.exists() and os.getenv("REQUIRE_REDIS") != "1",
                    reason="contract repo not checked out next to this one")
def test_responses_match_the_contract(client):
    spec = yaml.safe_load(CONTRACT.read_text(encoding="utf-8"))
    registry = Registry().with_resource("urn:risk", Resource.from_contents(spec, default_specification=DRAFT202012))

    def check(name: str, instance: dict) -> None:
        v = Draft202012Validator({"$ref": f"urn:risk#/components/schemas/{name}"}, registry=registry)
        assert not [e.message for e in v.iter_errors(instance)], name

    check("ScoreResponse", client.post("/v1/score", json=body(1)).json())
    check("ModelInfo", client.get("/v1/model").json())
    check("Health", client.get("/healthz").json())
    check("Problem", client.post("/v1/score", json={**body(2), "amount": 0}).json())


# ---- cost-based decisions and reasons (no Redis needed) ----

def test_cost_based_decisions_and_total_cost():
    scores = np.array([0.001, 0.2, 0.95])
    decisions = costs.decide(scores, hold=0.01, block=0.9)
    assert decisions.tolist() == [costs.APPROVE, costs.HOLD, costs.BLOCK]
    fraud, rupees = np.array([1, 0, 0]), np.array([1_000.0, 50.0, 50.0])
    c = costs.Costs()
    assert costs.total_cost(decisions, fraud, rupees, c) == 1_000 + 50 + 20 + 500


def test_amount_aware_holds_big_uncertain_transfers_but_not_small_ones():
    p = np.array([0.05, 0.05])
    choice = costs.amount_aware(p, np.array([100.0, 100_000.0]), costs.Costs())
    assert choice.tolist() == [costs.APPROVE, costs.HOLD]


def test_reasons_use_the_strongest_pushes_and_real_values():
    features = {"src_count_5m": 6, "is_new_payee": 1.0, "log_amount": 4.0, "hour": 3}
    names = ["src_count_5m", "is_new_payee", "log_amount", "hour"]
    out = explain.reasons(features, [2.0, 1.0, 0.1, 0.5], names)
    assert [x["code"] for x in out] == ["velocity_5m_high", "new_payee", "risky_hour"]     # 0.1 is too small
    assert out[0]["detail"] == "6 transfers from this account in the last 5 minutes."
    assert explain._inr(1_234_567_89) == "₹12,34,567.89"


def test_score_joins_the_callers_trace(client, spans):
    """The ledger sends traceparent; our server span and every step inside it must be in the ledger's trace,
    with the ledger's span as parent. Otherwise a payment's trace stops at the ledger."""
    trace_id, ledger_span = "4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7"
    response = client.post("/v1/score", json=body(77, amount=900_000_00),
                           headers={"traceparent": f"00-{trace_id}-{ledger_span}-01"})
    assert response.status_code == 200
    finished = spans.get_finished_spans()
    assert {format(s.context.trace_id, "032x") for s in finished} == {trace_id}
    server = next(s for s in finished if s.name == "POST /v1/score")
    assert format(server.parent.span_id, "016x") == ledger_span
    names = {s.name for s in finished}
    assert {"risk.features", "risk.predict", "risk.record"} <= names
    assert server.attributes["risk.decision"] == response.json()["decision"]
    assert not any("acc_" in str(v) for s in finished for v in s.attributes.values())   # no account ids


def test_every_prediction_runs_on_one_thread(client, monkeypatch):
    """LightGBM's default (a thread per core) starved Redis on the same machine: 27 of 22,955 requests got a 503,
    against 0 of 55,838 with one thread (docs/load-test.md). Both calls must say so: the score and the reasons."""
    booster, seen = client.app.state.model.booster, []

    class Spy:
        def predict(self, row, **kwargs):
            seen.append((kwargs.get("pred_contrib", False), kwargs.get("num_threads")))
            return booster.predict(row, **kwargs)

    monkeypatch.setattr(client.app.state.model, "booster", Spy())
    for n in range(12):                                        # a burst to new payees: some held, so reasons run too
        assert client.post("/v1/score", json=body(n, dst=2 + n, amount=900_000)).status_code == 200
    assert {contrib for contrib, _ in seen} == {False, True}
    assert {threads for _, threads in seen} == {1}
