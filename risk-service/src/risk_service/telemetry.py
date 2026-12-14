"""OpenTelemetry for the risk service. The FastAPI instrumentation reads the caller's W3C traceparent header, so
the ledger's span becomes the parent of ours: one trace from payment to score. Spans are exported only when
TRACING_EXPORT=true (OTLP/HTTP to OTEL_EXPORTER_OTLP_ENDPOINT, default http://localhost:4318); otherwise the API
is a no-op. Batch export: scoring never waits for telemetry, and if the backend is down spans are dropped."""

from __future__ import annotations

import os
from collections.abc import Mapping

from opentelemetry import trace
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor, SimpleSpanProcessor, SpanExporter

TRACER = trace.get_tracer("risk_service")


def setup_tracing(service_name: str = "risk-service", exporter: SpanExporter | None = None,
                  env: Mapping[str, str] | None = None) -> TracerProvider | None:
    env = os.environ if env is None else env
    if exporter is not None:
        processor = SimpleSpanProcessor(exporter)
    elif env.get("TRACING_EXPORT", "").strip().lower() in ("1", "true", "yes"):
        from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter

        base = env.get("OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4318").rstrip("/")
        processor = BatchSpanProcessor(OTLPSpanExporter(endpoint=f"{base}/v1/traces", timeout=2))
    else:
        return None
    provider = TracerProvider(resource=Resource.create({"service.name": service_name}))
    provider.add_span_processor(processor)
    trace.set_tracer_provider(provider)
    return provider
