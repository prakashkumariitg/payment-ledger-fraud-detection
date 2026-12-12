package dev.prakash.ledger.risk;

/**
 * Seam for the fraud decision. Today: a placeholder that approves everything. On 23 Dec: an HTTP client for the
 * risk service with a 50 ms timeout and a rules fallback. The posting code does not change when it is swapped.
 *
 * <p>Called before any locks are taken: slow work must never happen while holding account locks.
 */
public interface RiskDecider {

    RiskDecision decide(RiskRequest request);
}
