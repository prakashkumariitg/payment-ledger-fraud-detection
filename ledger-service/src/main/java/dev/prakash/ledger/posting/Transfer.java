package dev.prakash.ledger.posting;

import java.time.OffsetDateTime;
import java.util.Map;

public record Transfer(
        String id,
        String sourceAccountId,
        String destinationAccountId,
        long amount,
        String currency,
        String status,
        String description,
        String riskDecision,
        String riskSource,
        Map<String, String> metadata,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    /** Short form used by tests: no risk decision or metadata. */
    public Transfer(String id, String sourceAccountId, String destinationAccountId, long amount, String currency,
            String status, String description, OffsetDateTime createdAt) {
        this(id, sourceAccountId, destinationAccountId, amount, currency, status, description, null, null, Map.of(),
                createdAt, createdAt);
    }
}
