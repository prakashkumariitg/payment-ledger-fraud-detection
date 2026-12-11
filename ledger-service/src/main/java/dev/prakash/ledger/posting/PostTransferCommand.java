package dev.prakash.ledger.posting;

import java.util.Map;

/** A request to move {@code amount} paise from the source account to the destination account. */
public record PostTransferCommand(
        String sourceAccountId,
        String destinationAccountId,
        long amount,
        String currency,
        String description,
        Map<String, String> metadata) {

    public PostTransferCommand(String sourceAccountId, String destinationAccountId, long amount, String currency,
            String description) {
        this(sourceAccountId, destinationAccountId, amount, currency, description, Map.of());
    }
}
