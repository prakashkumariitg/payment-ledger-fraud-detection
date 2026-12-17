package dev.prakash.ledger.common;

import com.github.f4b6a3.ulid.UlidCreator;

/**
 * Prefixed ULIDs: the prefix says what kind of object it is, and the ULID part sorts by creation time.
 * Monotonic ULIDs stay in order even when several are created in the same millisecond.
 */
public final class Ids {

    private Ids() {
    }

    public static String newAccountId() {
        return "acc_" + UlidCreator.getMonotonicUlid();
    }

    public static String newIntentId() {
        return "int_" + UlidCreator.getMonotonicUlid();
    }

    public static String newDisputeId() {
        return "dsp_" + UlidCreator.getMonotonicUlid();
    }

    public static String newPayoutId() {
        return "pay_" + UlidCreator.getMonotonicUlid();
    }

    public static String newTransferId() {
        return "trf_" + UlidCreator.getMonotonicUlid();
    }

    public static String newEntryId() {
        return "ent_" + UlidCreator.getMonotonicUlid();
    }
}
