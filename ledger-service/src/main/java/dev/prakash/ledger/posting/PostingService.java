package dev.prakash.ledger.posting;

import java.util.List;

import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountRepository;
import dev.prakash.ledger.common.Ids;
import dev.prakash.ledger.common.LedgerException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Posts a transfer as a balanced pair of journal entries: a DEBIT on the source and a CREDIT on the destination,
 * for the same amount. Everything happens in one database transaction, so either the transfer and both entries are
 * saved, or nothing is. The database also refuses to commit an unbalanced transfer (deferred trigger in V1).
 *
 * <p>Not yet handled here (planned): insufficient funds and row locking (Mon 14 Dec), idempotency keys (Tue 15),
 * holds (Fri 18), fraud decisions (Wed 23).
 */
@Service
public class PostingService {

    private final AccountRepository accounts;
    private final TransferRepository transfers;
    private final JournalEntryRepository entries;

    public PostingService(AccountRepository accounts, TransferRepository transfers, JournalEntryRepository entries) {
        this.accounts = accounts;
        this.transfers = transfers;
        this.entries = entries;
    }

    @Transactional
    public PostedTransfer post(PostTransferCommand cmd) {
        validate(cmd);
        Account source = requireActive(cmd.sourceAccountId());
        Account destination = requireActive(cmd.destinationAccountId());
        if (!source.currency().equals(cmd.currency()) || !destination.currency().equals(cmd.currency())) {
            throw new LedgerException("currency_mismatch", "both accounts must hold " + cmd.currency());
        }

        String transferId = Ids.newTransferId();
        transfers.insert(new Transfer(transferId, source.id(), destination.id(), cmd.amount(), cmd.currency(),
                "posted", cmd.description(), null));

        // The two sides of the posting. Same amount, opposite directions: they sum to zero.
        JournalEntry debit = new JournalEntry(Ids.newEntryId(), transferId, source.id(), Direction.DEBIT,
                cmd.amount(), cmd.currency(), null, null);
        JournalEntry credit = new JournalEntry(Ids.newEntryId(), transferId, destination.id(), Direction.CREDIT,
                cmd.amount(), cmd.currency(), null, null);
        entries.insert(debit);
        entries.insert(credit);

        Transfer saved = transfers.findById(transferId).orElseThrow();
        List<JournalEntry> written = entries.findByTransferId(transferId);
        return new PostedTransfer(saved, written);
    }

    private static void validate(PostTransferCommand cmd) {
        if (cmd.amount() <= 0) {
            throw LedgerException.validation("amount must be greater than 0 (in paise)");
        }
        if (cmd.sourceAccountId() == null || cmd.destinationAccountId() == null) {
            throw LedgerException.validation("source_account_id and destination_account_id are required");
        }
        if (cmd.sourceAccountId().equals(cmd.destinationAccountId())) {
            throw new LedgerException("same_account", "source and destination must be different accounts");
        }
        if (!"INR".equals(cmd.currency())) {
            throw LedgerException.validation("currency must be INR in v0.1");
        }
        if (cmd.description() != null && cmd.description().length() > 500) {
            throw LedgerException.validation("description must be at most 500 characters");
        }
    }

    private Account requireActive(String accountId) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> LedgerException.notFound("account", accountId));
        if (!account.isActive()) {
            throw new LedgerException("account_not_active", "account " + accountId + " is " + account.status());
        }
        return account;
    }
}
