package dev.prakash.ledger.risk;

/**
 * Seam for the fraud decision. In production: {@link ResilientRiskDecider} (risk service with a 50 ms timeout,
 * circuit breaker and rules fallback). Tests swap in a scripted one. The posting code doesn't change either way.
 *
 * <p>Called before any locks are taken: slow work must never happen while holding account locks.
 */
public interface RiskDecider {

    RiskDecision decide(RiskRequest request);
}
