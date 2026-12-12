package dev.prakash.ledger.api;

import dev.prakash.ledger.common.LedgerException;

/** Contract: POST requests must send an Idempotency-Key header of 8-255 characters. */
final class IdempotencyKeys {

    /** Keys are unique per client. Until OAuth arrives (January) every request has this one owner. */
    static final String OWNER_UNTIL_AUTH = "anonymous";

    private IdempotencyKeys() {
    }

    static void validate(String key) {
        if (key == null || key.length() < 8 || key.length() > 255) {
            throw LedgerException.validation("Idempotency-Key header must be 8-255 characters");
        }
    }
}
