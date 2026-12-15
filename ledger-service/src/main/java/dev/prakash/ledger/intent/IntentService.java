package dev.prakash.ledger.intent;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import dev.prakash.ledger.common.Ids;
import dev.prakash.ledger.common.LedgerException;
import dev.prakash.ledger.posting.PostingService;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Action intents: the agent asks, a human confirms. State machine:
 * <pre>
 *   awaiting_confirmation ─confirm (human token)─► executed
 *            ├─cancel─► cancelled
 *            └─15 min pass─► expired   (computed when read: no job needed for correctness)
 * </pre>
 * Every query is scoped to the caller's owner id: someone else's intent, dispute or transfer is "not found"
 * (404, not 403), so ids can't be probed. Confirm runs in ONE transaction: lock the intent row, re-check its
 * state, then the dispute row, the hold void (if any) and the intent's new status commit together or not at all.
 * A second confirm (another tab, another key) waits on the row lock and then finds "executed": runs once.
 */
@Service
public class IntentService {

    static final Map<String, String> REASONS = Map.of(
            "not_recognized", "not recognised", "duplicate", "duplicate payment", "wrong_amount", "wrong amount",
            "service_not_received", "service not received", "other", "other");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
            .withZone(ZoneId.of("Asia/Kolkata"));

    public record Intent(String id, String type, String transferId, String reason, String details, String status,
            String summary, String disputeId, OffsetDateTime createdAt, OffsetDateTime expiresAt) {
    }

    public record Dispute(String id, String transferId, String reason, String details, String status,
            OffsetDateTime createdAt) {
    }

    private record Target(String id, long amount, String status, OffsetDateTime createdAt, String sourceOwner,
            String sourceName, String destinationOwner, String destinationName) {
    }

    // The status a reader sees: an unconfirmed intent past its deadline is expired, whatever the column says.
    private static final String INTENT_COLUMNS = """
            id, type, transfer_id, reason, details,
            CASE WHEN status = 'awaiting_confirmation' AND expires_at <= now() THEN 'expired' ELSE status END AS status,
            summary, dispute_id, created_at, expires_at""";

    private final JdbcClient jdbc;
    private final PostingService posting;

    public IntentService(JdbcClient jdbc, PostingService posting) {
        this.jdbc = jdbc;
        this.posting = posting;
    }

    @Transactional
    public Intent create(Principal p, String transferId, String reason, String details) {
        if (reason == null || !REASONS.containsKey(reason)) {
            throw LedgerException.validation("reason must be one of " + REASONS.keySet());
        }
        if (details != null && details.length() > 1000) {
            throw LedgerException.validation("details must be at most 1000 characters");
        }
        Target t = target(transferId).filter(x -> owns(p, x))
                .orElseThrow(() -> LedgerException.notFound("transfer", transferId));
        if (!"posted".equals(t.status()) && !"held".equals(t.status())) {
            throw new LedgerException("transfer_not_disputable",
                    "only posted or held transfers can be disputed; this one is " + t.status());
        }
        if (openDispute(transferId)) {
            throw new LedgerException("already_disputed", "transfer " + transferId + " already has an open dispute");
        }
        // The text the human confirms is written HERE from the real records. The model's free text (details) is
        // left out, so a fooled model can't mislead the human through it.
        boolean sent = p.ownerId().equals(t.sourceOwner());
        String summary = "Open a dispute on your %s transfer %s %s on %s (reason: %s).".formatted(
                Inr.format(t.amount()), sent ? "to" : "from", sent ? t.destinationName() : t.sourceName(),
                DAY.format(t.createdAt()), REASONS.get(reason));
        if (sent && "held".equals(t.status())) {
            summary += " This payment is on hold: confirming cancels it and releases the reserved "
                    + Inr.format(t.amount()) + ".";
        }
        String id = Ids.newIntentId();
        jdbc.sql("""
                INSERT INTO action_intents (id, owner_id, type, transfer_id, reason, details, summary, expires_at)
                VALUES (:id, :owner, 'create_dispute', :transfer, :reason, :details, :summary,
                        now() + interval '15 minutes')""")
                .param("id", id).param("owner", p.ownerId()).param("transfer", transferId).param("reason", reason)
                .param("details", details).param("summary", summary).update();
        return get(p, id);
    }

    @Transactional(readOnly = true)
    public Intent get(Principal p, String id) {
        return find(p, id, false).orElseThrow(() -> LedgerException.notFound("action intent", id));
    }

    @Transactional
    public Intent confirm(Principal p, String id) {
        Intent i = lockAwaiting(p, id);
        Target t = target(i.transferId()).orElseThrow();
        if (openDispute(t.id())) {
            throw new LedgerException("already_disputed", "transfer " + t.id() + " already has an open dispute");
        }
        String disputeId = Ids.newDisputeId();
        try {
            jdbc.sql("""
                    INSERT INTO disputes (id, transfer_id, owner_id, reason, details, intent_id)
                    VALUES (:id, :transfer, :owner, :reason, :details, :intent)""")
                    .param("id", disputeId).param("transfer", t.id()).param("owner", p.ownerId())
                    .param("reason", i.reason()).param("details", i.details()).param("intent", id).update();
        } catch (DuplicateKeyException e) {     // another intent's confirm won the race for this transfer
            throw new LedgerException("already_disputed", "transfer " + t.id() + " already has an open dispute");
        }
        // The payer says "not me" about money that hasn't moved yet: cancel the hold. Nothing to reverse.
        // A posted transfer keeps its entries; a reviewer decides, and a refund would be a NEW reversal transfer.
        if (p.ownerId().equals(t.sourceOwner())) {
            posting.voidIfStillHeld(t.id());
        }
        int changed = jdbc.sql("""
                UPDATE action_intents SET status = 'executed', dispute_id = :dispute, resolved_at = now()
                WHERE id = :id AND status = 'awaiting_confirmation'""")
                .param("dispute", disputeId).param("id", id).update();
        if (changed != 1) {      // can't happen under the row lock; if it ever does, roll everything back
            throw new LedgerException("intent_not_awaiting_confirmation", "intent " + id + " is no longer awaiting");
        }
        return get(p, id);
    }

    @Transactional
    public Intent cancel(Principal p, String id) {
        lockAwaiting(p, id);
        // Conditional as well as locked: the state check and the change can never drift apart.
        int changed = jdbc.sql("""
                UPDATE action_intents SET status = 'cancelled', resolved_at = now()
                WHERE id = :id AND status = 'awaiting_confirmation' AND expires_at > now()""")
                .param("id", id).update();
        if (changed != 1) {
            throw new LedgerException("intent_not_awaiting_confirmation", "intent " + id + " is no longer awaiting");
        }
        return get(p, id);
    }

    @Transactional(readOnly = true)
    public Dispute dispute(Principal p, String id) {
        return jdbc.sql("""
                SELECT id, transfer_id, reason, details, status, created_at FROM disputes
                WHERE id = :id AND owner_id = :owner""")
                .param("id", id).param("owner", p.ownerId())
                .query((rs, n) -> new Dispute(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getObject(6, OffsetDateTime.class)))
                .optional().orElseThrow(() -> LedgerException.notFound("dispute", id));
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    /** Locks the caller's intent row (FOR UPDATE) and checks it can still be confirmed or cancelled. */
    private Intent lockAwaiting(Principal p, String id) {
        Intent i = find(p, id, true).orElseThrow(() -> LedgerException.notFound("action intent", id));
        if (!"awaiting_confirmation".equals(i.status())) {
            throw new LedgerException("intent_not_awaiting_confirmation", "intent " + id + " is " + i.status());
        }
        return i;
    }

    private Optional<Intent> find(Principal p, String id, boolean lock) {
        return jdbc.sql("SELECT " + INTENT_COLUMNS + " FROM action_intents WHERE id = :id AND owner_id = :owner"
                        + (lock ? " FOR UPDATE" : ""))
                .param("id", id).param("owner", p.ownerId())
                .query((rs, n) -> new Intent(rs.getString("id"), rs.getString("type"), rs.getString("transfer_id"),
                        rs.getString("reason"), rs.getString("details"), rs.getString("status"),
                        rs.getString("summary"), rs.getString("dispute_id"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("expires_at", OffsetDateTime.class)))
                .optional();
    }

    private Optional<Target> target(String transferId) {
        return jdbc.sql("""
                SELECT t.id, t.amount,
                       CASE WHEN t.status = 'held' AND t.hold_expires_at <= now() THEN 'expired' ELSE t.status END,
                       t.created_at, s.owner_id, s.owner_name, d.owner_id, d.owner_name
                FROM transfers t
                JOIN accounts s ON s.id = t.source_account_id
                JOIN accounts d ON d.id = t.destination_account_id
                WHERE t.id = :id""")
                .param("id", transferId)
                .query((rs, n) -> new Target(rs.getString(1), rs.getLong(2), rs.getString(3),
                        rs.getObject(4, OffsetDateTime.class), rs.getString(5), rs.getString(6), rs.getString(7),
                        rs.getString(8)))
                .optional();
    }

    private static boolean owns(Principal p, Target t) {
        return p.ownerId().equals(t.sourceOwner()) || p.ownerId().equals(t.destinationOwner());
    }

    private boolean openDispute(String transferId) {
        return jdbc.sql("SELECT count(*) FROM disputes WHERE transfer_id = :t AND status IN ('open', 'under_review')")
                .param("t", transferId).query(Long.class).single() > 0;
    }
}
