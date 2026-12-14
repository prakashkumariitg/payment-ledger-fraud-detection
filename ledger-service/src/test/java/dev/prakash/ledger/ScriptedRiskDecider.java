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

    private volatile RiskDecider delegate;

    /** Route decisions to a real decider (e.g. one pointed at a fake risk service) until reset(). */
    public void delegateTo(RiskDecider decider) {
        delegate = decider;
    }

    public void reset() {
        next.set(RiskDecision.approve("rules_fallback"));
        delegate = null;
    }

    @Override
    public RiskDecision decide(RiskRequest request) {
        RiskDecider d = delegate;
        return d != null ? d.decide(request) : next.get();
    }
}
