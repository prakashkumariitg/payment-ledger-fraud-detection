package dev.prakash.ledger.account;

import java.time.OffsetDateTime;

public record Account(
        String id,
        String ownerName,
        String currency,
        AccountType type,
        String status,
        OffsetDateTime createdAt) {

    public boolean isActive() {
        return "active".equals(status);
    }
}
