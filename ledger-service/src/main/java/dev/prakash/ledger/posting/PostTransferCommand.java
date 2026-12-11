package dev.prakash.ledger.posting;

/** A request to move {@code amount} paise from the source account to the destination account. */
public record PostTransferCommand(
        String sourceAccountId,
        String destinationAccountId,
        long amount,
        String currency,
        String description) {
}
