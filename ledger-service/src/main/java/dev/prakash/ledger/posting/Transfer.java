package dev.prakash.ledger.posting;

import java.time.OffsetDateTime;

public record Transfer(
        String id,
        String sourceAccountId,
        String destinationAccountId,
        long amount,
        String currency,
        String status,
        String description,
        OffsetDateTime createdAt) {
}
