package dev.prakash.ledger.risk;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * The fraud decision the ledger actually uses: the model via the risk service, protected by a 50 ms timeout and a
 * circuit breaker, falling back to {@link RulesRiskDecider}. A payment never waits on, or fails because of, the
 * risk service. Every fallback is logged, counted (metric {@code ledger.risk.fallback}) and recorded on the
 * transfer as {@code source = rules_fallback}.
 */
@Component
public class ResilientRiskDecider implements RiskDecider {

    private static final Logger log = LoggerFactory.getLogger(ResilientRiskDecider.class);

    private final RiskServiceClient client;
    private final CircuitBreaker breaker;
    private final RulesRiskDecider fallback;
    private final MeterRegistry meters;
    private final Tracer tracer;
    private final Propagator propagator;

    @Autowired                                              // the one Spring uses (the other is for tests)
    public ResilientRiskDecider(
            @Value("${ledger.risk.url:http://localhost:8090}") String url,
            @Value("${ledger.risk.connect-timeout:PT0.02S}") Duration connectTimeout,
            @Value("${ledger.risk.timeout:PT0.05S}") Duration timeout,
            @Value("${ledger.risk.breaker.failures:5}") int failures,
            @Value("${ledger.risk.breaker.open-for:PT5S}") Duration openFor,
            JsonMapper json, RulesRiskDecider fallback, MeterRegistry meters,
            ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
        this(new RiskServiceClient(url, connectTimeout, timeout, json),
                new CircuitBreaker(failures, openFor, Clock.systemUTC()), fallback, meters,
                tracer.getIfAvailable(() -> Tracer.NOOP), propagator.getIfAvailable(() -> Propagator.NOOP));
        log.info("risk service at {} (timeout {} ms, breaker opens after {} failures for {} s)", url,
                timeout.toMillis(), failures, openFor.toSeconds());
    }

    public ResilientRiskDecider(RiskServiceClient client, CircuitBreaker breaker, RulesRiskDecider fallback,
            MeterRegistry meters) {
        this(client, breaker, fallback, meters, Tracer.NOOP, Propagator.NOOP);
    }

    public ResilientRiskDecider(RiskServiceClient client, CircuitBreaker breaker, RulesRiskDecider fallback,
            MeterRegistry meters, Tracer tracer, Propagator propagator) {
        this.client = client;
        this.breaker = breaker;
        this.fallback = fallback;
        this.meters = meters;
        this.tracer = tracer;
        this.propagator = propagator;
    }

    /** Before real traffic: pay the first-call costs now, not on a customer's payment. */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        boolean ready = client.warmUp();
        log.info("risk service warm-up: {}", ready ? "ready" : "not reachable yet (rules will be used until it is)");
    }

    /**
     * One span "risk.decide" per transfer (who decided, what, and why it fell back), with a CLIENT span for the
     * HTTP call. Java's HttpClient isn't instrumented automatically, so the W3C traceparent header is injected
     * here by hand: without it the risk service would start a separate trace and the payment's trace would stop
     * at the ledger. Only decision facts go on spans, never account ids or amounts.
     */
    @Override
    public RiskDecision decide(RiskRequest request) {
        Span span = tracer.nextSpan().name("risk.decide").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            RiskDecision decision = decideInSpan(request, span);
            span.tag("risk.source", decision.source());
            span.tag("risk.decision", decision.decision());
            return decision;
        } finally {
            span.end();
        }
    }

    private RiskDecision decideInSpan(RiskRequest request, Span span) {
        if (fallback.isInternal(request)) {             // deposits from system accounts aren't customer payments:
            return fallback.decide(request);            // the model was never trained on them
        }
        if (!breaker.allowRequest()) {
            return fallBack(request, span, "circuit_open", null);
        }
        CircuitBreaker.State before = breaker.state();
        try {
            RiskDecision decision = callRiskService(request);
            breaker.onSuccess();
            if (before != CircuitBreaker.State.CLOSED) {
                log.info("risk service recovered: circuit closed");
            }
            return decision;
        } catch (RiskCallException e) {
            if (e.kind().countsAgainstBreaker()) {
                breaker.onFailure();
                if (breaker.state() == CircuitBreaker.State.OPEN && before != CircuitBreaker.State.OPEN) {
                    log.warn("risk service failing: circuit OPEN, using rules for every transfer for a while");
                }
            } else {
                breaker.onIgnored();
                log.error("risk service rejected our request (a ledger bug?) for {}: {}", request.transferId(),
                        e.getMessage());
            }
            return fallBack(request, span, e.kind().name().toLowerCase(), e.getMessage());
        } catch (RuntimeException e) {                  // never let an unexpected error fail the payment
            breaker.onFailure();
            return fallBack(request, span, "unexpected", e.toString());
        }
    }

    private RiskDecision callRiskService(RiskRequest request) {
        // a builder, because the span kind can only be set there; its parent is the current span (risk.decide)
        Span call = tracer.spanBuilder().name("POST /v1/score").kind(Span.Kind.CLIENT)
                .remoteServiceName("risk-service").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(call)) {
            Map<String, String> headers = new HashMap<>();
            propagator.inject(call.context(), headers, Map::put);     // traceparent: our trace, this span
            return client.score(request, headers);
        } catch (RiskCallException e) {
            call.tag("error.type", e.kind().name().toLowerCase());
            call.error(e);
            throw e;
        } finally {
            call.end();
        }
    }

    private RiskDecision fallBack(RiskRequest request, Span span, String reason, String detail) {
        span.tag("risk.fallback_reason", reason);
        meters.counter("ledger.risk.fallback", "reason", reason).increment();
        RiskDecision decision = fallback.decide(request);
        log.warn("risk fallback for {}: reason={} decision={}{}", request.transferId(), reason, decision.decision(),
                detail == null ? "" : " (" + detail + ")");
        return decision;
    }

    CircuitBreaker.State breakerState() {
        return breaker.state();
    }
}
