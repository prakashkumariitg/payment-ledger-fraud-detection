package dev.prakash.ledger.payout;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import dev.prakash.ledger.payout.Payout.State;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** All times come from the database clock. */
@Repository
public class PayoutRepository {

    private static final String COLUMNS = "id, source_account_id, bank_account, amount, fee, currency, state, "
            + "failure_code, reserve_transfer_id, attempts, created_at, updated_at";

    private final JdbcClient jdbc;

    public PayoutRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(String id, String source, String bankAccount, long amount, long fee, String reserveTransferId) {
        jdbc.sql("""
                INSERT INTO payouts (id, source_account_id, bank_account, amount, fee, currency, reserve_transfer_id)
                VALUES (:id, :source, :bank, :amount, :fee, 'INR', :reserve)
                """).param("id", id).param("source", source).param("bank", bankAccount).param("amount", amount)
                .param("fee", fee).param("reserve", reserveTransferId).update();
    }

    public Optional<Payout> find(String id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payouts WHERE id = :id").param("id", id).query(this::map).optional();
    }

    /** Row-locks the payout until the transaction ends. Always taken BEFORE any account lock. */
    Payout lock(String id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payouts WHERE id = :id FOR UPDATE").param("id", id)
                .query(this::map).single();
    }

    /**
     * Takes one due payout for {@code lease}. SKIP LOCKED: workers never wait for each other. If the worker dies, the
     * payout becomes due again when the lease runs out; nothing has to notice the death.
     */
    Optional<String> claimDue(Duration lease) {
        return jdbc.sql("""
                UPDATE payouts SET next_attempt_at = now() + make_interval(secs => :lease)
                 WHERE id = (SELECT id FROM payouts WHERE next_attempt_at <= now()
                              ORDER BY next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING id
                """).param("lease", seconds(lease)).query(String.class).optional();
    }

    /** Saves the next state. Must run in the transaction that moved the money for the step just done. */
    void advance(String id, State to, String failureCode, Duration nextAttemptIn) {
        jdbc.sql("""
                UPDATE payouts SET state = :to, failure_code = COALESCE(failure_code, :failure), attempts = 0,
                       next_attempt_at = CASE WHEN :finished THEN NULL ELSE now() + make_interval(secs => :next) END,
                       updated_at = now()
                 WHERE id = :id
                """).param("id", id).param("to", to.db()).param("failure", failureCode, java.sql.Types.VARCHAR)
                .param("finished", to.finished()).param("next", seconds(nextAttemptIn)).update();
    }

    void recordStep(String payoutId, String step, String transferId) {
        jdbc.sql("INSERT INTO payout_steps (payout_id, step, transfer_id) VALUES (:p, :s, :t)")
                .param("p", payoutId).param("s", step).param("t", transferId).update();
    }

    /** Step → transfer id, in the order the steps ran. */
    public Map<String, String> steps(String payoutId) {
        Map<String, String> steps = new LinkedHashMap<>();
        jdbc.sql("SELECT step, transfer_id FROM payout_steps WHERE payout_id = :p ORDER BY transfer_id")
                .param("p", payoutId).query((rs, n) -> steps.put(rs.getString(1), rs.getString(2))).list();
        return steps;
    }

    /** Same state, tried again after {@code wait}; returns how many tries have failed so far. */
    int retryIn(String id, Duration wait) {
        return jdbc.sql("""
                UPDATE payouts SET attempts = attempts + 1, next_attempt_at = now() + make_interval(secs => :wait)
                 WHERE id = :id AND next_attempt_at IS NOT NULL RETURNING attempts
                """).param("id", id).param("wait", seconds(wait)).query(Integer.class).optional().orElse(0);
    }

    void checkAgainIn(String id, Duration wait) {
        jdbc.sql("UPDATE payouts SET next_attempt_at = now() + make_interval(secs => :wait) WHERE id = :id")
                .param("id", id).param("wait", seconds(wait)).update();
    }

    /** A held reserve transfer was resolved: make its payout due now. Anything else: no row matches, no effect. */
    int wakeWaitingOn(String transferId) {
        return jdbc.sql("UPDATE payouts SET next_attempt_at = now() "
                + "WHERE reserve_transfer_id = :t AND state = 'awaiting_review'").param("t", transferId).update();
    }

    private static double seconds(Duration d) {
        return d.toMillis() / 1000.0;
    }

    private Payout map(ResultSet rs, int n) throws SQLException {
        return new Payout(rs.getString("id"), rs.getString("source_account_id"), rs.getString("bank_account"),
                rs.getLong("amount"), rs.getLong("fee"), rs.getString("currency"), State.of(rs.getString("state")),
                rs.getString("failure_code"), rs.getString("reserve_transfer_id"), rs.getInt("attempts"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class));
    }
}
