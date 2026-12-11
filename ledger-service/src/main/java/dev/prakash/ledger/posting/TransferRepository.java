package dev.prakash.ledger.posting;

import java.time.OffsetDateTime;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TransferRepository {

    private final JdbcClient jdbc;

    public TransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Transfer t) {
        jdbc.sql("""
                INSERT INTO transfers (id, source_account_id, destination_account_id, amount, currency, status, description)
                VALUES (:id, :source, :destination, :amount, :currency, :status, :description)
                """)
                .param("id", t.id())
                .param("source", t.sourceAccountId())
                .param("destination", t.destinationAccountId())
                .param("amount", t.amount())
                .param("currency", t.currency())
                .param("status", t.status())
                .param("description", t.description())
                .update();
    }

    public Optional<Transfer> findById(String id) {
        return jdbc.sql("""
                SELECT id, source_account_id, destination_account_id, amount, currency, status, description, created_at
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
                        rs.getObject("created_at", OffsetDateTime.class)))
                .optional();
    }
}
