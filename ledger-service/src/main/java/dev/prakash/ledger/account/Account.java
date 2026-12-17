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

    /** Seeded by V7. Clearing holds exactly the payouts in flight (checked by InvariantChecker); fees is our income. */
    public static final String PAYOUT_CLEARING_ID = "acc_00000000000000000000000002";
    public static final String PAYOUT_FEES_ID = "acc_00000000000000000000000003";

    /** Accounts only the payout saga may move money to or from. */
    public static boolean isInternal(String id) {
        return PAYOUT_CLEARING_ID.equals(id) || PAYOUT_FEES_ID.equals(id);
    }

    public boolean isActive() {
        return "active".equals(status);
    }
}
