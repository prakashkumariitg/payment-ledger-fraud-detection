package dev.prakash.ledger.api;

import dev.prakash.ledger.common.LedgerException;

/**
 * Contract: POST requests must send an Idempotency-Key header of 8-255 characters.
 * Today (14 Dec) the key is only validated. Storing and replaying responses arrives on Tue 15 Dec.
 */
final class IdempotencyKeys {

    private IdempotencyKeys() {
    }

    static void validate(String key) {
        if (key == null || key.length() < 8 || key.length() > 255) {
            throw LedgerException.validation("Idempotency-Key header must be 8-255 characters");
        }
    }
}
