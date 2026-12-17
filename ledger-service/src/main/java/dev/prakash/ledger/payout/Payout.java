package dev.prakash.ledger.payout;

import java.time.OffsetDateTime;
import java.util.Locale;

/** One payout to an outside bank. {@link #state} names the step that comes NEXT. */
public record Payout(
        String id,
        String sourceAccountId,
        String bankAccount,
        long amount,
        long fee,
        String currency,
        State state,
        String failureCode,
        String reserveTransferId,
        int attempts,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    public enum State {
        RESERVING, AWAITING_REVIEW, CHARGING_FEE, SENDING, SETTLING, REFUNDING_FEE, REFUNDING, COMPLETED, FAILED;

        public String db() {
            return name().toLowerCase(Locale.ROOT);
        }

        static State of(String db) {
            return valueOf(db.toUpperCase(Locale.ROOT));
        }

        public boolean finished() {
            return this == COMPLETED || this == FAILED;
        }
    }
}
