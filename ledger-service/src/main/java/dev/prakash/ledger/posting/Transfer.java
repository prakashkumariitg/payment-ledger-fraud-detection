package dev.prakash.ledger.posting;

import java.time.OffsetDateTime;
import java.util.Map;

import dev.prakash.ledger.risk.RiskDecision;

public record Transfer(
        String id,
        String sourceAccountId,
        String destinationAccountId,
        long amount,
        String currency,
        String status,
        String description,
        RiskDecision risk,                 // null for reversals and rows written before risk existed
        OffsetDateTime holdExpiresAt,      // set while held
        String reversesTransferId,         // set on a reversal: the transfer it undoes
        Map<String, String> metadata,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    /** Short form used by tests: no risk decision, hold, reversal or metadata. */
    public Transfer(String id, String sourceAccountId, String destinationAccountId, long amount, String currency,
            String status, String description, OffsetDateTime createdAt) {
        this(id, sourceAccountId, destinationAccountId, amount, currency, status, description, null, null, null,
                Map.of(), createdAt, createdAt);
    }

    public boolean isHeld() {
        return "held".equals(status);
    }
}
