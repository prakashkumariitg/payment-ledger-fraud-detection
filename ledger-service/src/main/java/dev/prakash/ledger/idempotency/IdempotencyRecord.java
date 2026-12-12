package dev.prakash.ledger.idempotency;

/** One stored Idempotency-Key. {@code expired} is computed by the database clock. */
record IdempotencyRecord(
        String owner,
        String key,
        String requestHash,
        String status,
        Integer responseCode,
        String responseBody,
        boolean expired) {

    boolean isCompleted() {
        return "completed".equals(status);
    }
}
