package dev.prakash.ledger.risk;

import org.springframework.stereotype.Component;

/** Approves every transfer until the risk service is wired in (Wed 23 Dec). */
@Component
class PlaceholderRiskDecider implements RiskDecider {

    @Override
    public RiskDecision decide(RiskRequest request) {
        return RiskDecision.approve("rules_fallback");
    }
}
