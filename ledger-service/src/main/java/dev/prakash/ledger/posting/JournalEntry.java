package dev.prakash.ledger.posting;

import java.time.OffsetDateTime;

/** One side of a balanced posting. Never updated or deleted once written. */
public record JournalEntry(
        String id,
        String transferId,
        String accountId,
        Direction direction,
        long amount,
        String currency,
        String reversesEntryId,
        OffsetDateTime createdAt) {

    /** +amount for a credit, -amount for a debit. Every transfer's signed amounts sum to 0. */
    public long signedAmount() {
        return direction == Direction.CREDIT ? amount : -amount;
    }
}
