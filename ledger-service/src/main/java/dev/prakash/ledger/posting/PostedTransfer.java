package dev.prakash.ledger.posting;

import java.util.List;

/** The result of posting: the transfer row plus the debit and credit entries written for it. */
public record PostedTransfer(Transfer transfer, List<JournalEntry> entries) {
}
