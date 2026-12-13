package dev.prakash.ledger.risk;

import java.time.Instant;

/** What the fraud check sees: the proposed transfer, before any money moves. Mirrors ScoreRequest in the contract. */
public record RiskRequest(String transferId, String sourceAccountId, String destinationAccountId, long amount,
        String currency, Instant requestedAt) {
}
