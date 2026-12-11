package dev.prakash.ledger.account;

import java.time.OffsetDateTime;
import java.util.Map;

public record Account(
        String id,
        String ownerName,
        String currency,
        AccountType type,
        String status,
        Map<String, String> metadata,
        OffsetDateTime createdAt) {

    /** Id of the system account seeded by V2: money enters the ledger from here. */
    public static final String EXTERNAL_FUNDING_ID = "acc_00000000000000000000000001";

    public boolean isActive() {
        return "active".equals(status);
    }
}
