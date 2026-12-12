package dev.prakash.ledger.risk;

public record RiskRequest(String sourceAccountId, String destinationAccountId, long amount, String currency) {
}
