package dev.prakash.ledger.account;

import java.time.OffsetDateTime;
import java.util.Optional;

import dev.prakash.ledger.common.JsonColumns;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

    private final JdbcClient jdbc;
    private final JsonColumns json;

    public AccountRepository(JdbcClient jdbc, JsonColumns json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void insert(Account account) {
        jdbc.sql("""
                INSERT INTO accounts (id, owner_name, currency, type, status, metadata)
                VALUES (:id, :ownerName, :currency, :type, :status, CAST(:metadata AS jsonb))
                """)
                .param("id", account.id())
                .param("ownerName", account.ownerName())
                .param("currency", account.currency())
                .param("type", account.type().dbValue())
                .param("status", account.status())
                .param("metadata", json.toJson(account.metadata()))
                .update();
    }

    /**
     * Row-locks the account until the transaction ends (COMMIT or ROLLBACK). Other transactions that try to lock
     * the same account wait. Returns false if the account does not exist.
     */
    /** The user this account belongs to (tokens act for a user). */
    public void setOwner(String id, String ownerId) {
        jdbc.sql("UPDATE accounts SET owner_id = :owner WHERE id = :id").param("owner", ownerId).param("id", id).update();
    }

    public boolean lockForUpdate(String id) {
        return jdbc.sql("SELECT id FROM accounts WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query(String.class)
                .optional()
                .isPresent();
    }

    public Optional<Account> findById(String id) {
        return jdbc.sql("""
                SELECT id, owner_name, currency, type, status, metadata::text AS metadata, created_at
                  FROM accounts
                 WHERE id = :id
                """)
                .param("id", id)
                .query((rs, rowNum) -> new Account(
                        rs.getString("id"),
                        rs.getString("owner_name"),
                        rs.getString("currency"),
                        AccountType.fromDb(rs.getString("type")),
                        rs.getString("status"),
                        json.toMap(rs.getString("metadata")),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .optional();
    }
}
