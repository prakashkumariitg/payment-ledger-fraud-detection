package dev.prakash.ledger.common;

import java.util.Map;

/** Contract rule: up to 20 string key-value pairs, values at most 500 characters. */
public final class Metadata {

    private Metadata() {
    }

    public static void validate(Map<String, String> metadata) {
        if (metadata == null) {
            return;
        }
        if (metadata.size() > 20) {
            throw LedgerException.validation("metadata may have at most 20 keys");
        }
        for (Map.Entry<String, String> e : metadata.entrySet()) {
            if (e.getKey().isEmpty() || e.getKey().length() > 40) {
                throw LedgerException.validation("metadata keys must be 1-40 characters");
            }
            if (e.getValue() == null || e.getValue().length() > 500) {
                throw LedgerException.validation("metadata values must be strings of at most 500 characters");
            }
        }
    }
}
