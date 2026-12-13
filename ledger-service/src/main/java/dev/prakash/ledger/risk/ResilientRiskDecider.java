package dev.prakash.ledger.risk;

import java.time.Clock;
import java.time.Duration;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    @Autowired                                              // the one Spring uses (the other is for tests)
    public ResilientRiskDecider(
            @Value("${ledger.risk.url:http://localhost:8090}") String url,
            @Value("${ledger.risk.connect-timeout:PT0.02S}") Duration connectTimeout,
            @Value("${ledger.risk.timeout:PT0.05S}") Duration timeout,
            @Value("${ledger.risk.breaker.failures:5}") int failures,
            @Value("${ledger.risk.breaker.open-for:PT5S}") Duration openFor,
            JsonMapper json, RulesRiskDecider fallback, MeterRegistry meters) {
        this(new RiskServiceClient(url, connectTimeout, timeout, json),
                new CircuitBreaker(failures, openFor, Clock.systemUTC()), fallback, meters);
        log.info("risk service at {} (timeout {} ms, breaker opens after {} failures for {} s)", url,
                timeout.toMillis(), failures, openFor.toSeconds());
    }

    public ResilientRiskDecider(RiskServiceClient client, CircuitBreaker breaker, RulesRiskDecider fallback,
            MeterRegistry meters) {
        this.client = client;
        this.breaker = breaker;
        this.fallback = fallback;
        this.meters = meters;
    }

    /** Before real traffic: pay the first-call costs now, not on a customer's payment. */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        boolean ready = client.warmUp();
        log.info("risk service warm-up: {}", ready ? "ready" : "not reachable yet (rules will be used until it is)");
    }

    @Override
    public RiskDecision decide(RiskRequest request) {
        if (fallback.isInternal(request)) {             // deposits from system accounts aren't customer payments:
            return fallback.decide(request);            // the model was never trained on them
        }
        if (!breaker.allowRequest()) {
            return fallBack(request, "circuit_open", null);
        }
        CircuitBreaker.State before = breaker.state();
        try {
            RiskDecision decision = client.score(request);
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
            return fallBack(request, e.kind().name().toLowerCase(), e.getMessage());
        } catch (RuntimeException e) {                  // never let an unexpected error fail the payment
            breaker.onFailure();
            return fallBack(request, "unexpected", e.toString());
        }
    }

    private RiskDecision fallBack(RiskRequest request, String reason, String detail) {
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
