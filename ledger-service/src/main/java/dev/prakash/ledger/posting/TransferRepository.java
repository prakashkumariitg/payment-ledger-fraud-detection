package dev.prakash.ledger.posting;

import java.time.OffsetDateTime;
import java.util.Optional;

import dev.prakash.ledger.common.JsonColumns;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TransferRepository {

    private final JdbcClient jdbc;
    private final JsonColumns json;

    public TransferRepository(JdbcClient jdbc, JsonColumns json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void insert(Transfer t) {
        jdbc.sql("""
                INSERT INTO transfers (id, source_account_id, destination_account_id, amount, currency, status,
                                       description, risk_decision, risk_source, metadata)
                VALUES (:id, :source, :destination, :amount, :currency, :status,
                        :description, :riskDecision, :riskSource, CAST(:metadata AS jsonb))
                """)
                .param("id", t.id())
                .param("source", t.sourceAccountId())
                .param("destination", t.destinationAccountId())
                .param("amount", t.amount())
                .param("currency", t.currency())
                .param("status", t.status())
                .param("description", t.description())
                .param("riskDecision", t.riskDecision())
                .param("riskSource", t.riskSource())
                .param("metadata", json.toJson(t.metadata()))
                .update();
    }

    public Optional<Transfer> findById(String id) {
        return jdbc.sql("""
                SELECT id, source_account_id, destination_account_id, amount, currency, status, description,
                       risk_decision, risk_source, metadata::text AS metadata, created_at, updated_at
                  FROM transfers
                 WHERE id = :id
                """)
                .param("id", id)
                .query((rs, rowNum) -> new Transfer(
                        rs.getString("id"),
                        rs.getString("source_account_id"),
                        rs.getString("destination_account_id"),
                        rs.getLong("amount"),
                        rs.getString("currency"),
                        rs.getString("status"),
                        rs.getString("description"),
                        rs.getString("risk_decision"),
                        rs.getString("risk_source"),
                        json.toMap(rs.getString("metadata")),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)))
                .optional();
    }
}
