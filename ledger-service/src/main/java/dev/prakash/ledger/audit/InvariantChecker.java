package dev.prakash.ledger.audit;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Verifies the books from the raw entries, independently of the code that wrote them (reconciliation).
 * Returns a list of human-readable violations; an empty list means the ledger is consistent.
 */
@Component
public class InvariantChecker {

    private final JdbcClient jdbc;

    public InvariantChecker(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Runs all checks in one REPEATABLE READ snapshot, so concurrent writes can't cause false alarms. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<String> findViolations() {
        List<String> violations = new ArrayList<>();

        // 1. Across the whole ledger, credits - debits = 0.
        long net = jdbc.sql("""
                SELECT COALESCE(SUM(CASE direction WHEN 'credit' THEN amount ELSE -amount END), 0)
                  FROM journal_entries
                """).query(Long.class).single();
        if (net != 0) {
            violations.add("ledger does not sum to zero: net = " + net);
        }

        // 2. No user account has a negative balance.
        jdbc.sql("""
                SELECT a.id, SUM(CASE e.direction WHEN 'credit' THEN e.amount ELSE -e.amount END) AS balance
                  FROM accounts a
                  JOIN journal_entries e ON e.account_id = a.id
                 WHERE a.type = 'user'
                 GROUP BY a.id
                HAVING SUM(CASE e.direction WHEN 'credit' THEN e.amount ELSE -e.amount END) < 0
                """)
                .query((rs, n) -> "user account " + rs.getString("id") + " is negative: " + rs.getLong("balance"))
                .list()
                .forEach(violations::add);

        // 3. Every posted transfer has exactly one debit on its source and one credit on its destination,
        //    both for the transfer's amount.
        jdbc.sql("""
                SELECT t.id
                  FROM transfers t
                 WHERE t.status = 'posted'
                   AND (   (SELECT COUNT(*) FROM journal_entries e WHERE e.transfer_id = t.id) <> 2
                        OR NOT EXISTS (SELECT 1 FROM journal_entries e
                                        WHERE e.transfer_id = t.id AND e.account_id = t.source_account_id
                                          AND e.direction = 'debit' AND e.amount = t.amount)
                        OR NOT EXISTS (SELECT 1 FROM journal_entries e
                                        WHERE e.transfer_id = t.id AND e.account_id = t.destination_account_id
                                          AND e.direction = 'credit' AND e.amount = t.amount))
                """)
                .query((rs, n) -> "posted transfer " + rs.getString("id") + " does not have a matching debit/credit pair")
                .list()
                .forEach(violations::add);

        // 4. Transfers that are not posted (held, voided, expired, blocked) moved no money.
        jdbc.sql("""
                SELECT DISTINCT t.id, t.status
                  FROM transfers t
                  JOIN journal_entries e ON e.transfer_id = t.id
                 WHERE t.status <> 'posted'
                """)
                .query((rs, n) -> rs.getString("status") + " transfer " + rs.getString("id") + " has entries")
                .list()
                .forEach(violations::add);

        // 5. No user account has reserved more than it holds: posted - pending_debits >= 0.
        jdbc.sql("""
                SELECT a.id,
                       COALESCE((SELECT SUM(CASE e.direction WHEN 'credit' THEN e.amount ELSE -e.amount END)
                                   FROM journal_entries e WHERE e.account_id = a.id), 0)
                     - COALESCE((SELECT SUM(t.amount) FROM transfers t
                                  WHERE t.source_account_id = a.id AND t.status = 'held'
                                    AND t.hold_expires_at > now()), 0) AS available
                  FROM accounts a
                 WHERE a.type = 'user'
                """)
                .query((rs, n) -> rs.getLong("available") < 0
                        ? "user account " + rs.getString("id") + " has negative available balance: "
                                + rs.getLong("available")
                        : null)
                .list().stream().filter(Objects::nonNull)
                .forEach(violations::add);

        return violations;
    }
}
