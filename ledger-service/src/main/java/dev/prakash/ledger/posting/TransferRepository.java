package dev.prakash.ledger.posting;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import dev.prakash.ledger.common.JsonColumns;
import dev.prakash.ledger.outbox.OutboxRepository;
import dev.prakash.ledger.risk.RiskDecision;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TransferRepository {

    private static final String COLUMNS = """
            id, source_account_id, destination_account_id, amount, currency, status, description,
            risk_decision, risk_score, risk_source, risk_model_version, risk_reasons::text AS risk_reasons,
            hold_expires_at, reverses_transfer_id, metadata::text AS metadata, created_at, updated_at""";

    private final JdbcClient jdbc;
    private final JsonColumns json;

    public TransferRepository(JdbcClient jdbc, JsonColumns json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void insert(Transfer t) {
        insert(t, null);
    }

    /** {@code holdFor} is set for held transfers: the expiry is computed by the database clock. */
    public void insert(Transfer t, Duration holdFor) {
        RiskDecision risk = t.risk();
        jdbc.sql("""
                INSERT INTO transfers (id, source_account_id, destination_account_id, amount, currency, status,
                                       description, risk_decision, risk_score, risk_source, risk_model_version,
                                       risk_reasons, hold_expires_at, reverses_transfer_id, metadata)
                VALUES (:id, :source, :destination, :amount, :currency, :status,
                        :description, :riskDecision, :riskScore, :riskSource, :riskModelVersion,
                        CAST(:riskReasons AS jsonb), now() + (CAST(:holdSeconds AS bigint) * interval '1 second'),
                        :reverses, CAST(:metadata AS jsonb))
                """)
                .param("id", t.id())
                .param("source", t.sourceAccountId())
                .param("destination", t.destinationAccountId())
                .param("amount", t.amount())
                .param("currency", t.currency())
                .param("status", t.status())
                .param("description", t.description())
                .param("riskDecision", risk == null ? null : risk.decision())
                .param("riskScore", risk == null || risk.score() == null ? null : BigDecimal.valueOf(risk.score()))
                .param("riskSource", risk == null ? null : risk.source())
                .param("riskModelVersion", risk == null ? null : risk.modelVersion())
                .param("riskReasons", json.reasonsToJson(risk == null ? null : risk.reasons()))
                .param("holdSeconds", holdFor == null ? null : holdFor.toSeconds())
                .param("reverses", t.reversesTransferId())
                .param("metadata", json.toJson(t.metadata()))
                .update();
    }

    public Optional<Transfer> findById(String id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transfers WHERE id = :id")
                .param("id", id).query(this::map).optional();
    }

    /**
     * Newest first, keyset-paged: {@code beforeId} is the last id of the previous page. ULIDs sort by creation time,
     * so "newest first" is ORDER BY id DESC and the id itself is the cursor. With an account, each half of the
     * UNION ALL walks its own (account, id DESC) index and stops after {@code limit} rows; a transfer can't appear
     * in both halves because source and destination always differ.
     */
    public List<Transfer> list(String accountId, String status, String beforeId, int limit) {
        String filters = " AND (CAST(:status AS text) IS NULL OR status = :status)"
                + " AND (CAST(:before AS text) IS NULL OR id < :before)";
        String sql = accountId == null
                ? "SELECT " + COLUMNS + " FROM transfers WHERE true" + filters + " ORDER BY id DESC LIMIT :limit"
                : """
                  SELECT * FROM (
                    (SELECT %1$s FROM transfers WHERE source_account_id = :account%2$s ORDER BY id DESC LIMIT :limit)
                    UNION ALL
                    (SELECT %1$s FROM transfers WHERE destination_account_id = :account%2$s ORDER BY id DESC LIMIT :limit)
                  ) t ORDER BY id DESC LIMIT :limit""".formatted(COLUMNS, filters);
        return jdbc.sql(sql)
                .param("account", accountId)
                .param("status", status)
                .param("before", beforeId)
                .param("limit", limit)
                .query(this::map).list();
    }

    /** Row-locks the transfer until the transaction ends, so post / void / expiry can't overlap. */
    public Optional<Transfer> lockById(String id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transfers WHERE id = :id FOR UPDATE")
                .param("id", id).query(this::map).optional();
    }

    /** Uses the database clock, like everything else time-related. */
    public boolean holdExpired(String id) {
        return jdbc.sql("SELECT hold_expires_at <= now() FROM transfers WHERE id = :id")
                .param("id", id).query(Boolean.class).single();
    }

    public void updateStatus(String id, String status) {
        jdbc.sql("UPDATE transfers SET status = :status, updated_at = now() WHERE id = :id")
                .param("id", id).param("status", status).update();
    }

    /** Money reserved by this account's held transfers that have not expired (lazy expiry: no job needed). */
    public long pendingDebits(String accountId) {
        return jdbc.sql("""
                SELECT COALESCE(SUM(amount), 0) FROM transfers
                 WHERE source_account_id = :a AND status = 'held' AND hold_expires_at > now()
                """).param("a", accountId).query(Long.class).single();
    }

    /**
     * Marks overdue holds as expired, with one outbox event per expired hold in the same statement. Safe against a
     * concurrent post/void: under READ COMMITTED, the UPDATE waits for a row locked by post/void, then re-checks
     * status = 'held' and skips rows that were resolved.
     */
    public int expireDueHolds() {
        return jdbc.sql("""
                WITH expired AS (
                  UPDATE transfers SET status = 'expired', updated_at = now()
                   WHERE status = 'held' AND hold_expires_at <= now()
                  RETURNING *),
                events AS (
                  INSERT INTO outbox (type, aggregate_id, payload)
                  SELECT 'transfer.expired', t.id, %s FROM expired t
                  RETURNING 1)
                SELECT COUNT(*) FROM events
                """.formatted(OutboxRepository.PAYLOAD)).query(Integer.class).single();
    }

    public Optional<String> findReversalOf(String transferId) {
        return jdbc.sql("SELECT id FROM transfers WHERE reverses_transfer_id = :id")
                .param("id", transferId).query(String.class).optional();
    }

    private Transfer map(ResultSet rs, int rowNum) throws SQLException {
        String decision = rs.getString("risk_decision");
        BigDecimal score = rs.getBigDecimal("risk_score");
        RiskDecision risk = decision == null ? null : new RiskDecision(decision,
                score == null ? null : score.doubleValue(), rs.getString("risk_source"),
                rs.getString("risk_model_version"), json.toReasons(rs.getString("risk_reasons")));
        return new Transfer(
                rs.getString("id"),
                rs.getString("source_account_id"),
                rs.getString("destination_account_id"),
                rs.getLong("amount"),
                rs.getString("currency"),
                rs.getString("status"),
                rs.getString("description"),
                risk,
                rs.getObject("hold_expires_at", OffsetDateTime.class),
                rs.getString("reverses_transfer_id"),
                json.toMap(rs.getString("metadata")),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
