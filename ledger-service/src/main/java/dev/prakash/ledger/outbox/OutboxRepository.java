package dev.prakash.ledger.outbox;

import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Writes outbox rows. Called INSIDE the transaction that changes a transfer, so the event commits or rolls back
 * with the change: no lost events (change without event) and no phantom events (event without change).
 *
 * <p>The event is built in SQL from the transfer row as it stands after the change, so it can't disagree with what
 * was committed. Type = "transfer." + the new status.
 */
@Repository
public class OutboxRepository {

    /** The event's data, from a transfers row aliased {@code t}. Shared with the bulk expiry statement. */
    public static final String PAYLOAD = """
            jsonb_build_object(
              'transfer_id', t.id, 'status', t.status,
              'source_account_id', t.source_account_id, 'destination_account_id', t.destination_account_id,
              'amount', t.amount, 'currency', t.currency,
              'reverses_transfer_id', t.reverses_transfer_id,
              'risk_decision', t.risk_decision, 'risk_source', t.risk_source,
              'occurred_at', t.updated_at)""";

    private final JdbcClient jdbc;

    public OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Records "this transfer just changed": one event for its current state. Must run in the changing transaction. */
    public void recordTransferEvent(String transferId) {
        int rows = jdbc.sql("INSERT INTO outbox (type, aggregate_id, payload) SELECT 'transfer.' || t.status, t.id, "
                + PAYLOAD + " FROM transfers t WHERE t.id = :id")
                .param("id", transferId).update();
        if (rows != 1) {
            throw new IllegalStateException("no transfer " + transferId + " to record an event for");
        }
    }

    /** Oldest unpublished events, row-locked; SKIP LOCKED lets a second relay take the next batch instead of waiting. */
    List<Pending> lockUnpublished(int limit) {
        return jdbc.sql("""
                SELECT id, aggregate_id,
                       jsonb_build_object('event_id', event_id, 'type', type, 'version', 1,
                                          'occurred_at', created_at, 'data', payload)::text AS message
                  FROM outbox WHERE published_at IS NULL ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED
                """).param("limit", limit)
                .query((rs, n) -> new Pending(rs.getLong("id"), rs.getString("aggregate_id"), rs.getString("message")))
                .list();
    }

    void markPublished(List<Long> ids) {
        jdbc.sql("UPDATE outbox SET published_at = now() WHERE id IN (:ids)").param("ids", ids).update();
    }

    int deletePublishedBefore(java.time.Duration retention) {
        return jdbc.sql("DELETE FROM outbox WHERE published_at < now() - make_interval(secs => :s)")
                .param("s", retention.toSeconds()).update();
    }

    record Pending(long id, String key, String message) {
    }
}
