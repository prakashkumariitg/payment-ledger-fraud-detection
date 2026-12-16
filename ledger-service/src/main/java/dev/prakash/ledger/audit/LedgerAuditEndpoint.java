package dev.prakash.ledger.audit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * GET /actuator/ledgeraudit: runs the reconciliation checks on the LIVE ledger and returns the row counts a load test
 * needs to reconcile what it sent with what was stored. Read-only; on the management endpoints, which must not be
 * reachable from the internet in a real deployment (separate port / network policy, plus auth).
 */
@Component
@Endpoint(id = "ledgeraudit")
public class LedgerAuditEndpoint {

    private final InvariantChecker checker;
    private final JdbcClient jdbc;

    public LedgerAuditEndpoint(InvariantChecker checker, JdbcClient jdbc) {
        this.checker = checker;
        this.jdbc = jdbc;
    }

    @ReadOperation
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)   // counts and checks: one snapshot
    public Map<String, Object> audit() {
        List<String> violations = checker.findViolations();
        Map<String, Long> byStatus = new LinkedHashMap<>();
        jdbc.sql("SELECT status, COUNT(*) AS n FROM transfers GROUP BY status ORDER BY status")
                .query((rs, n) -> byStatus.put(rs.getString("status"), rs.getLong("n"))).list();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("consistent", violations.isEmpty());
        result.put("violations", violations.size() > 50 ? violations.subList(0, 50) : violations);
        result.put("violationCount", violations.size());
        result.put("transfers", byStatus.values().stream().mapToLong(Long::longValue).sum());
        result.put("transfersByStatus", byStatus);
        result.put("journalEntries", jdbc.sql("SELECT COUNT(*) FROM journal_entries").query(Long.class).single());
        result.put("outboxEvents", jdbc.sql("SELECT COUNT(*) FROM outbox").query(Long.class).single());
        result.put("outboxUnpublished",
                jdbc.sql("SELECT COUNT(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single());
        result.put("accounts", jdbc.sql("SELECT COUNT(*) FROM accounts").query(Long.class).single());
        return result;
    }
}
