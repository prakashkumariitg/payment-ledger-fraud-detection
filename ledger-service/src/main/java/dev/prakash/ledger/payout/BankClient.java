package dev.prakash.ledger.payout;

/**
 * The outside bank. Contract: the same {@code reference} is paid at most once, and a repeat gets the original answer.
 * That makes "send it again" a safe way to ask "did you pay it?".
 */
public interface BankClient {

    /** @throws BankOutcomeUnknown when we can't tell whether the bank paid (timeout, broken connection, 5xx, ...) */
    Answer pay(String reference, String bankAccount, long amount, String currency);

    /** A definite answer. {@code refusalReason} is null when the bank paid. */
    record Answer(boolean paid, String refusalReason) {
    }

    class BankOutcomeUnknown extends RuntimeException {
        public BankOutcomeUnknown(String message) {
            super(message);
        }
    }
}
