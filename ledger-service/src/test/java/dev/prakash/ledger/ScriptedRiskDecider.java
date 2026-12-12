package dev.prakash.ledger;

import java.util.concurrent.atomic.AtomicReference;

import dev.prakash.ledger.risk.RiskDecider;
import dev.prakash.ledger.risk.RiskDecision;
import dev.prakash.ledger.risk.RiskRequest;

/** Test stand-in for the fraud check: approves by default; a test can make the next decisions hold or block. */
public class ScriptedRiskDecider implements RiskDecider {

    private final AtomicReference<RiskDecision> next = new AtomicReference<>(RiskDecision.approve("rules_fallback"));

    public void willReturn(RiskDecision decision) {
        next.set(decision);
    }

    public void reset() {
        next.set(RiskDecision.approve("rules_fallback"));
    }

    @Override
    public RiskDecision decide(RiskRequest request) {
        return next.get();
    }
}
