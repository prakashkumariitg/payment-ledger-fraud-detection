# 0008: Distributed tracing across ledger and risk service

Date: 26 Dec 2026 · Status: accepted

## Context

A payment crosses two processes and two languages (Java ledger → Python risk service), with a 50 ms budget for
the risk call. Separate logs can't show where one payment's time went, or link a fallback to its cause.

## Decision

- **OpenTelemetry** end to end, OTLP/HTTP to Jaeger (platform stack), W3C `traceparent` propagation.
- **Ledger:** `spring-boot-starter-opentelemetry` (Micrometer Tracing + OTel bridge). Spring's server span reads
  `traceparent`; `risk.decide` records source, decision and fallback reason; a CLIENT span wraps the risk call.
  The JDK `HttpClient` has no automatic instrumentation, so the decider injects `traceparent` with Micrometer's
  `Propagator` (the HTTP client only takes extra headers and knows nothing about tracing).
- **Risk service:** FastAPI instrumentation (reads `traceparent`; health checks and ASGI receive/send spans
  excluded as noise) plus spans for features, predict, explain, record; decision facts as attributes, never
  account ids or amounts.
- **Export opt-in** (`TRACING_EXPORT=true`), batch processors, sampling 100% in dev (Spring defaults to 10%).
- **Test per hop:** the ledger test posts a payment with a known `traceparent` and checks that the server span is
  its child and that the fake risk service receives the same trace id with the ledger's client span as parent
  (mutation-checked: removing the injection fails it). The risk test checks extraction the same way.

## Consequences

- Seen: a warm payment spends 11.5 ms on the risk call (7.6 ms inside the service). The FIRST payment after
  startup spent 37.8 ms on it, close to the 50 ms timeout, even with the warm-up call: 15.1 ms inside the risk
  service (its first scoring request), ~23 ms not yet explained (JDK client, JIT, first-request setup?).
  Follow-up: measure, then decide whether the warm-up should score a dummy request.
- 18 Dec, after limiting LightGBM to one thread: median of 6 warm payments 33 ms, risk call 9.0 ms (3.8 ms inside).
- Log lines carry `[traceId-spanId]`: a fallback WARN leads straight to the trace with the failed client span.
- The seed script's transfers now meet the real model, which holds brand-new demo accounts; the seed releases
  holds through the normal review endpoint and says so.
