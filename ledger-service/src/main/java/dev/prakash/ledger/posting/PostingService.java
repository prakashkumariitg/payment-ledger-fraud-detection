package dev.prakash.ledger.posting;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountRepository;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.common.Ids;
import dev.prakash.ledger.common.LedgerException;
import dev.prakash.ledger.common.Metadata;
import dev.prakash.ledger.outbox.OutboxRepository;
import dev.prakash.ledger.risk.RiskDecider;
import dev.prakash.ledger.risk.RiskDecision;
import dev.prakash.ledger.risk.RiskRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates and resolves transfers. A transfer's life:
 *
 * <pre>
 *   approve ─► posted                       (debit + credit written now)
 *   hold    ─► held ─► posted | voided | expired   (funds reserved; no entries until posted)
 *   block   ─► blocked                      (recorded; nothing moves)
 * </pre>
 *
 * <p>Concurrency: accounts are row-locked in sorted id order (no overdraft, no deadlock); resolving a hold also
 * locks the transfer row and re-checks its status, so post / void / expiry can't both win.
 *
 * <p>The fraud decision is fetched BEFORE any lock is taken: slow work never happens while holding locks.
 *
 * <p>Every state change also writes one outbox event in the same transaction (ADR 0011).
 */
@Service
public class PostingService {

    private final AccountRepository accounts;
    private final TransferRepository transfers;
    private final JournalEntryRepository entries;
    private final RiskDecider risk;
    private final TransactionTemplate tx;
    private final Duration holdFor;
    private final OutboxRepository outbox;

    public PostingService(AccountRepository accounts, TransferRepository transfers, JournalEntryRepository entries,
            RiskDecider risk, TransactionTemplate tx, @Value("${ledger.holds.ttl:PT24H}") Duration holdFor,
            OutboxRepository outbox) {
        this.outbox = outbox;
        this.accounts = accounts;
        this.transfers = transfers;
        this.entries = entries;
        this.risk = risk;
        this.tx = tx;
        this.holdFor = holdFor;
    }

    /** Creates a transfer: asks the fraud check first, then posts, holds or blocks it. */
    public PostedTransfer post(PostTransferCommand cmd) {
        if (Account.isInternal(cmd.sourceAccountId()) || Account.isInternal(cmd.destinationAccountId())) {
            throw LedgerException.validation("the payout accounts can't be used in transfers; create a payout");
        }
        // The id exists before the fraud check: the risk service keys its answer (and its retry handling) on it.
        String transferId = Ids.newTransferId();
        RiskDecision decision = assess(transferId, cmd);
        return tx.execute(status -> record(transferId, cmd, decision));
    }

    /** The fraud check alone. Call it with no locks held: it may take up to the 50 ms timeout. */
    public RiskDecision assess(String transferId, PostTransferCommand cmd) {
        validate(cmd);
        return risk.decide(new RiskRequest(transferId, cmd.sourceAccountId(), cmd.destinationAccountId(),
                cmd.amount(), cmd.currency(), Instant.now()));
    }

    /** Second half of {@link #post} for the payout saga: joins its transaction, with a decision made before it. */
    @Transactional
    public PostedTransfer postAssessed(String transferId, PostTransferCommand cmd, RiskDecision decision) {
        return record(transferId, cmd, decision);
    }

    /** A movement the ledger itself makes (payout fee, settlement): no fraud check. Joins the caller's transaction. */
    @Transactional
    public PostedTransfer postInternal(String source, String destination, long amount, String description) {
        PostTransferCommand cmd = new PostTransferCommand(source, destination, amount, "INR", description);
        validate(cmd);
        return record(Ids.newTransferId(), cmd, null);
    }

    private PostedTransfer record(String transferId, PostTransferCommand cmd, RiskDecision decision) {
        lockInOrder(cmd.sourceAccountId(), cmd.destinationAccountId());
        Account source = requireActive(cmd.sourceAccountId());
        Account destination = requireActive(cmd.destinationAccountId());
        if (!source.currency().equals(cmd.currency()) || !destination.currency().equals(cmd.currency())) {
            throw new LedgerException("currency_mismatch", "both accounts must hold " + cmd.currency());
        }

        if (decision != null && decision.isBlock()) {   // recorded for the audit trail; no money moves, so no funds check
            transfers.insert(newTransfer(transferId, cmd, "blocked", decision));
            outbox.recordTransferEvent(transferId);
            return new PostedTransfer(transfers.findById(transferId).orElseThrow(), List.of());
        }

        requireAvailable(source, cmd.amount());
        if (decision != null && decision.isHold()) {    // reserve: counted in pending_debits until posted, voided or expired
            transfers.insert(newTransfer(transferId, cmd, "held", decision), holdFor);
            outbox.recordTransferEvent(transferId);
            return new PostedTransfer(transfers.findById(transferId).orElseThrow(), List.of());
        }

        transfers.insert(newTransfer(transferId, cmd, "posted", decision));
        writeEntries(transferId, source.id(), destination.id(), cmd.amount(), cmd.currency(), null);
        outbox.recordTransferEvent(transferId);
        return new PostedTransfer(transfers.findById(transferId).orElseThrow(), entries.findByTransferId(transferId));
    }

    /** Reviewer approves a held transfer: the reserved money moves now. */
    @Transactional
    public PostedTransfer postHeld(String transferId) {
        Transfer t = lockHeld(transferId);
        requireActive(t.sourceAccountId());
        requireActive(t.destinationAccountId());
        // No funds check needed: the amount was reserved, so available stays >= 0 when it becomes posted.
        writeEntries(t.id(), t.sourceAccountId(), t.destinationAccountId(), t.amount(), t.currency(), null);
        transfers.updateStatus(t.id(), "posted");
        outbox.recordTransferEvent(t.id());
        return new PostedTransfer(transfers.findById(t.id()).orElseThrow(), entries.findByTransferId(t.id()));
    }

    /** Reviewer rejects a held transfer: the reservation is released; nothing ever moved. */
    @Transactional
    public PostedTransfer voidHeld(String transferId) {
        Transfer t = lockHeld(transferId);
        transfers.updateStatus(t.id(), "voided");
        outbox.recordTransferEvent(t.id());
        return new PostedTransfer(transfers.findById(t.id()).orElseThrow(), List.of());
    }

    /**
     * For a confirmed dispute by the payer: voids the transfer if it is still a live hold, else changes nothing
     * (it may have been posted by a reviewer or expired meanwhile). Joins the caller's transaction.
     */
    @Transactional
    public boolean voidIfStillHeld(String transferId) {
        Transfer t = transfers.findById(transferId)
                .orElseThrow(() -> LedgerException.notFound("transfer", transferId));
        lockInOrder(t.sourceAccountId(), t.destinationAccountId());
        t = transfers.lockById(transferId).orElseThrow();
        if (!t.isHeld() || transfers.holdExpired(transferId)) {
            return false;
        }
        transfers.updateStatus(t.id(), "voided");
        outbox.recordTransferEvent(t.id());
        return true;
    }

    /** Tidies the status column of overdue holds. Correctness does not depend on this running on time. */
    @Transactional
    public int expireDueHolds() {
        return transfers.expireDueHolds();
    }

    /** One page of transfers, newest first. Reads committed data only; takes no locks. */
    @Transactional(readOnly = true)
    public TransferPage list(String accountId, String status, String startingAfter, int limit) {
        List<Transfer> rows = transfers.list(accountId, status, startingAfter, limit + 1);   // one extra row...
        boolean hasMore = rows.size() > limit;                                                 // ...means "more"
        return new TransferPage(hasMore ? rows.subList(0, limit) : rows, hasMore);
    }

    public record TransferPage(List<Transfer> data, boolean hasMore) {
    }

    /**
     * Undoes a posted transfer with a NEW opposite transfer whose entries point at the originals
     * (reverses_entry_id). The original and its entries are never changed. Internal: used by disputes/refunds,
     * deliberately not exposed to API clients or the AI agent.
     */
    @Transactional
    public PostedTransfer reverse(String transferId, String reason) {
        Transfer original = transfers.findById(transferId)
                .orElseThrow(() -> LedgerException.notFound("transfer", transferId));
        lockInOrder(original.sourceAccountId(), original.destinationAccountId());
        original = transfers.lockById(transferId).orElseThrow();
        if (!"posted".equals(original.status()) || original.reversesTransferId() != null) {
            throw new LedgerException("transfer_not_reversible",
                    "only posted, non-reversal transfers can be reversed; this one is " + original.status());
        }
        if (transfers.findReversalOf(transferId).isPresent()) {
            throw new LedgerException("already_reversed", "transfer " + transferId + " was already reversed");
        }
        // The money goes back from the original destination, so it must still have it.
        requireAvailable(requireActive(original.destinationAccountId()), original.amount());

        String reversalId = Ids.newTransferId();
        transfers.insert(new Transfer(reversalId, original.destinationAccountId(), original.sourceAccountId(),
                original.amount(), original.currency(), "posted", "Reversal of " + transferId + ": " + reason,
                null, null, transferId, Map.of(), null, null));
        List<JournalEntry> written = new ArrayList<>();
        for (JournalEntry e : entries.findByTransferId(transferId)) {
            Direction opposite = e.direction() == Direction.DEBIT ? Direction.CREDIT : Direction.DEBIT;
            JournalEntry reversal = new JournalEntry(Ids.newEntryId(), reversalId, e.accountId(), opposite,
                    e.amount(), e.currency(), e.id(), null);
            entries.insert(reversal);
            written.add(reversal);
        }
        outbox.recordTransferEvent(reversalId);
        return new PostedTransfer(transfers.findById(reversalId).orElseThrow(), entries.findByTransferId(reversalId));
    }

    @Transactional(readOnly = true)
    public Transfer get(String id) {
        return transfers.findById(id).orElseThrow(() -> LedgerException.notFound("transfer", id));
    }

    @Transactional(readOnly = true)
    public long balanceOf(String accountId) {
        return entries.balanceOf(accountId);
    }

    @Transactional(readOnly = true)
    public Balance balance(String accountId) {
        return new Balance(entries.balanceOf(accountId), transfers.pendingDebits(accountId));
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    /** Locks accounts (sorted) then the transfer row, and checks it is still a live hold. */
    private Transfer lockHeld(String transferId) {
        Transfer t = transfers.findById(transferId)
                .orElseThrow(() -> LedgerException.notFound("transfer", transferId));
        lockInOrder(t.sourceAccountId(), t.destinationAccountId());
        t = transfers.lockById(transferId).orElseThrow();
        if (!t.isHeld()) {
            throw new LedgerException("transfer_not_held", "transfer " + transferId + " is " + t.status());
        }
        if (transfers.holdExpired(transferId)) {   // lazy expiry: don't wait for the job
            throw new LedgerException("transfer_not_held",
                    "the hold on transfer " + transferId + " expired at " + t.holdExpiresAt());
        }
        return t;
    }

    private void requireAvailable(Account account, long amount) {
        if (account.type() != AccountType.USER) {
            return;   // system accounts may go negative
        }
        Balance b = new Balance(entries.balanceOf(account.id()), transfers.pendingDebits(account.id()));
        if (b.available() < amount) {
            throw new LedgerException("insufficient_funds",
                    "available balance " + b.available() + " is less than amount " + amount);
        }
    }

    private void writeEntries(String transferId, String source, String destination, long amount, String currency,
            String reverses) {
        entries.insert(new JournalEntry(Ids.newEntryId(), transferId, source, Direction.DEBIT, amount, currency,
                reverses, null));
        entries.insert(new JournalEntry(Ids.newEntryId(), transferId, destination, Direction.CREDIT, amount,
                currency, reverses, null));
    }

    private static Transfer newTransfer(String id, PostTransferCommand cmd, String status, RiskDecision decision) {
        return new Transfer(id, cmd.sourceAccountId(), cmd.destinationAccountId(), cmd.amount(), cmd.currency(),
                status, cmd.description(), decision, null, null, cmd.metadata(), null, null);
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

    /** Always lock in sorted id order, so two opposite transfers can't deadlock. */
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
