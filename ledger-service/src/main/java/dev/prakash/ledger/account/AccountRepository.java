package dev.prakash.ledger.account;

import java.time.OffsetDateTime;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

    private final JdbcClient jdbc;

    public AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Account account) {
        jdbc.sql("""
                INSERT INTO accounts (id, owner_name, currency, type, status)
                VALUES (:id, :ownerName, :currency, :type, :status)
                """)
                .param("id", account.id())
                .param("ownerName", account.ownerName())
                .param("currency", account.currency())
                .param("type", account.type().dbValue())
                .param("status", account.status())
                .update();
    }

    public Optional<Account> findById(String id) {
        return jdbc.sql("""
                SELECT id, owner_name, currency, type, status, created_at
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
                        rs.getObject("created_at", OffsetDateTime.class)))
                .optional();
    }
}
