"""The risk service (contracts/risk-openapi.yaml):  uvicorn risk_service.app:app --port 8090

POST /v1/score  features from Redis → LightGBM → approve/hold/block with plain-language reasons
GET  /v1/model  loaded model version and cut-offs
GET  /healthz   ready only when the model is loaded and Redis answers
"""

from __future__ import annotations

import json
import logging
import os
import time
from contextlib import asynccontextmanager
from datetime import datetime
from pathlib import Path
from typing import Annotated, Literal

import lightgbm as lgb
import numpy as np
import redis
from fastapi import BackgroundTasks, FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, Response
from opentelemetry import trace
from opentelemetry.instrumentation.fastapi import FastAPIInstrumentor
from pydantic import BaseModel, ConfigDict, Field, StrictInt
from redis.backoff import NoBackoff
from redis.retry import Retry

from risk_service import explain
from risk_service.features import FEATURE_NAMES, Transfer
from risk_service.store import RedisFeatureState
from risk_service.telemetry import TRACER, setup_tracing

MODEL_DIR = Path(os.getenv("RISK_MODEL_DIR", Path(__file__).resolve().parents[2] / "model"))
REDIS_URL = os.getenv("RISK_REDIS_URL", "redis://localhost:6379/0")

TransferId = Annotated[str, Field(pattern=r"^trf_[0-9A-HJKMNP-TV-Z]{26}$")]
AccountId = Annotated[str, Field(pattern=r"^acc_[0-9A-HJKMNP-TV-Z]{26}$")]


class ScoreRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    transfer_id: TransferId
    source_account_id: AccountId
    destination_account_id: AccountId
    amount: Annotated[StrictInt, Field(ge=1)]        # paise; "100" or 1.5 are rejected
    currency: Literal["INR"]
    requested_at: datetime


class Model:
    """The loaded model, its cut-offs and metadata. Loaded once at startup."""

    def __init__(self, directory: Path) -> None:
        self.booster = lgb.Booster(model_file=str(directory / "model.txt"))
        thresholds = json.loads((directory / "thresholds.json").read_text(encoding="utf-8"))
        metrics = json.loads((directory / "metrics.json").read_text(encoding="utf-8"))
        self.hold, self.block = thresholds["hold"], thresholds["block"]
        self.version, self.trained_at = metrics["model_version"], metrics["trained_at"]

    def decide(self, score: float) -> str:
        return "block" if score >= self.block else "hold" if score >= self.hold else "approve"


def problem(status: int, code: str, detail: str) -> JSONResponse:
    title = {"validation_error": "Validation error", "unavailable": "Service unavailable"}[code]
    return JSONResponse({"type": f"https://errors.risk.local/{code}", "title": title, "status": status,
                         "code": code, "detail": detail}, status_code=status, media_type="application/problem+json")


log = logging.getLogger("risk_service")


def redis_from_url(url: str, timeout_s: float = 0.02) -> redis.Redis:
    """Fail fast so a Redis outage is a 503 at once. Retries are off EXPLICITLY: redis-py's default differs by
    constructor (Redis(host=, port=) retried with backoff, ~5 s per call measured; from_url didn't), and a
    refactor or upgrade must not silently hold every request for seconds."""
    return redis.Redis.from_url(url, socket_timeout=timeout_s, socket_connect_timeout=0.05,
                                retry=Retry(NoBackoff(), 0))


# Reads are on the request path: a tight timeout. Recording runs after the response is sent, so it can wait
# longer: with Redis's append-only file on, the first WRITE after a second of idle took ~28 ms on Docker Desktop
# (reads ~2 ms), which made every first score after a quiet spell a 503 (Gate D2 finding, 14 Dec).
WRITE_TIMEOUT_S = 0.5

# One row per request: LightGBM's default (a thread per core) spends more on coordinating threads than on the
# prediction. At 100 payments/s one thread cut the payment p99 from 72 to 27 ms (docs/load-test.md, 17 Dec).
PREDICT_THREADS = 1


def create_app(model_dir: Path = MODEL_DIR, redis_client: redis.Redis | None = None,
               write_client: redis.Redis | None = None) -> FastAPI:
    """redis_client serves the reads on the request path; write_client (default: the same client when one is given,
    else its own connection with a longer timeout) records scored transfers in the background."""
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.model = Model(model_dir)
        reads = redis_client or redis_from_url(REDIS_URL)
        writes = write_client or redis_client or redis_from_url(REDIS_URL, WRITE_TIMEOUT_S)
        app.state.store = RedisFeatureState(reads)
        app.state.recorder = RedisFeatureState(writes)
        yield

    app = FastAPI(title="Fraud Risk Scoring API", version="0.1.0", lifespan=lifespan)
    # server spans + reading the caller's traceparent; health checks would only be noise
    FastAPIInstrumentor.instrument_app(app, excluded_urls="healthz", exclude_spans=["receive", "send"])

    @app.exception_handler(RequestValidationError)
    async def invalid(_: Request, e: RequestValidationError) -> JSONResponse:
        first = e.errors()[0]
        field = ".".join(str(x) for x in first["loc"] if x != "body")
        return problem(400, "validation_error", f"{field}: {first['msg']}")

    # Plain (sync) handlers: FastAPI runs them in a thread pool, so blocking Redis calls don't stall the event loop.
    @app.post("/v1/score")
    def score(body: ScoreRequest, background: BackgroundTasks) -> Response:
        started = time.perf_counter()
        model: Model = app.state.model
        store: RedisFeatureState = app.state.store
        transfer = Transfer(body.transfer_id, body.requested_at.timestamp(), body.source_account_id,
                            body.destination_account_id, body.amount)
        server_span = trace.get_current_span()             # the HTTP server span, child of the ledger's
        try:
            with TRACER.start_as_current_span("risk.features"):        # one Redis read pipeline
                previous = store.previous_response(body.transfer_id)
                if previous is None:
                    features = store.features(transfer)
            if previous is not None:                       # a retry: same answer, not recorded twice
                server_span.set_attribute("risk.replayed", True)
                return Response(previous, media_type="application/json")
        except redis.RedisError as e:
            server_span.set_attribute("error.type", "redis_unavailable")
            # Without the history every account looks brand new: a confident wrong score. Say so instead; the
            # ledger then uses its rules fallback.
            return problem(503, "unavailable", f"live features unavailable ({type(e).__name__})")

        row = np.array([[features[n] for n in FEATURE_NAMES]], dtype=float)
        with TRACER.start_as_current_span("risk.predict"):
            p = float(model.booster.predict(row, num_threads=PREDICT_THREADS)[0])
            decision = model.decide(p)
        reasons = []
        if decision != "approve":   # SHAP costs ~2 ms (20x the prediction), so only when reasons are shown
            with TRACER.start_as_current_span("risk.explain"):
                contributions = model.booster.predict(row, pred_contrib=True, num_threads=PREDICT_THREADS)[0][:-1]   # last column: bias
                reasons = explain.reasons(features, list(contributions), FEATURE_NAMES)
        # decision facts only: no account ids or amounts on spans
        server_span.set_attribute("risk.decision", decision)
        server_span.set_attribute("risk.score", round(p, 4))
        server_span.set_attribute("risk.model_version", model.version)
        response = json.dumps({
            "transfer_id": body.transfer_id,
            "decision": decision,
            "score": round(p, 4),
            "reasons": reasons,
            "model_version": model.version,
            "scored_in_ms": round((time.perf_counter() - started) * 1000, 2),
        }, ensure_ascii=False)                             # "₹" as UTF-8, not \u20b9
        # Recording (the answer for replays + this transfer into the history) doesn't change THIS answer, so it runs
        # after the response is sent. Cost: a retry arriving within those few ms is scored again; SET NX still
        # keeps one stored answer and one history entry (the ledger doesn't retry).
        background.add_task(record, app.state.recorder, transfer, response)
        return Response(response, media_type="application/json")

    def record(recorder: RedisFeatureState, transfer: Transfer, response: str) -> None:
        with TRACER.start_as_current_span("risk.record") as span:
            try:
                if recorder.remember_response(transfer.transfer_id, response):
                    recorder.update(transfer)              # only the first scoring of a transfer counts
            except redis.RedisError as e:
                # The decision already went out and stands; only the history misses this transfer.
                span.set_attribute("error.type", "redis_unavailable")
                log.warning("risk: could not record %s (%s); its decision stands", transfer.transfer_id,
                            type(e).__name__)

    @app.get("/v1/model")
    def model_info() -> dict:
        m: Model = app.state.model
        return {"model_version": m.version, "trained_at": m.trained_at,
                "thresholds": {"hold": m.hold, "block": m.block}}

    @app.get("/healthz")
    def health() -> JSONResponse:
        try:
            redis_ok = bool(app.state.store.r.ping())
        except redis.RedisError:
            redis_ok = False
        loaded = getattr(app.state, "model", None) is not None
        ready = loaded and redis_ok
        return JSONResponse({"status": "ok" if ready else "degraded", "model_loaded": loaded,
                             "redis": "ok" if redis_ok else "down"}, status_code=200 if ready else 503)

    return app


setup_tracing("risk-service")      # only exports when TRACING_EXPORT=true
app = create_app()
