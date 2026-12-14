"""One tracing SDK for the test session, exporting to memory (the global provider can only be set once)."""

import pytest
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from risk_service.telemetry import setup_tracing

EXPORTER = InMemorySpanExporter()
setup_tracing("risk-service-test", exporter=EXPORTER)


@pytest.fixture
def spans():
    EXPORTER.clear()
    yield EXPORTER
    EXPORTER.clear()
