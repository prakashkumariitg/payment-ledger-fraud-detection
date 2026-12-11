package dev.prakash.ledger.posting;

import java.util.List;

import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountRepository;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.common.Ids;
import dev.prakash.ledger.common.LedgerException;
import dev.prakash.ledger.common.Metadata;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Posts a transfer as a balanced pair of journal entries: a DEBIT on the source and a CREDIT on the destination,
 * for the same amount. Everything happens in one database transaction, so either the transfer and both entries are
 * saved, or nothing is. The database also refuses to commit an unbalanced transfer (deferred trigger in V1).
 *
 * <p>Concurrency: both accounts are row-locked (SELECT ... FOR UPDATE) in sorted id order before the balance is read,
 * so parallel transfers from one account can't overdraw it, and opposite transfers can't deadlock.
 *
 * <p>Not yet handled here (planned): idempotency keys (Tue 15), holds (Fri 18), fraud decisions (Wed 23).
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

        // 1. Lock both accounts, always in sorted id order, so two opposite transfers (A->B and B->A) can't deadlock.
        //    Transfers touching the same account now run one at a time; others still run in parallel.
        lockInOrder(cmd.sourceAccountId(), cmd.destinationAccountId());

        // 2. Read them only after locking, so status and balance can't change under us until we commit.
        Account source = requireActive(cmd.sourceAccountId());
        Account destination = requireActive(cmd.destinationAccountId());
        if (!source.currency().equals(cmd.currency()) || !destination.currency().equals(cmd.currency())) {
            throw new LedgerException("currency_mismatch", "both accounts must hold " + cmd.currency());
        }

        // 3. User accounts may not go negative. System accounts (money entering/leaving the ledger) may.
        if (source.type() == AccountType.USER) {
            long balance = entries.balanceOf(source.id());
            if (balance < cmd.amount()) {
                throw new LedgerException("insufficient_funds",
                        "available balance " + balance + " is less than amount " + cmd.amount());
            }
        }

        String transferId = Ids.newTransferId();
        // Placeholder decision until the risk service is wired in (Wed 23 Dec): approve everything.
        transfers.insert(new Transfer(transferId, source.id(), destination.id(), cmd.amount(), cmd.currency(),
                "posted", cmd.description(), "approve", "rules_fallback", cmd.metadata(), null, null));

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

    @Transactional(readOnly = true)
    public Transfer get(String id) {
        return transfers.findById(id).orElseThrow(() -> LedgerException.notFound("transfer", id));
    }

    @Transactional(readOnly = true)
    public long balanceOf(String accountId) {
        return entries.balanceOf(accountId);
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
        Metadata.validate(cmd.metadata());
    }

    private void lockInOrder(String a, String b) {
        String first = a.compareTo(b) < 0 ? a : b;
        String second = first.equals(a) ? b : a;
        for (String id : new String[] {first, second}) {
            if (!accounts.lockForUpdate(id)) {
                throw LedgerException.notFound("account", id);
            }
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
