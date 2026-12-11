package dev.prakash.ledger.posting;

import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Insert and read journal entries. There is deliberately no update or delete method: entries are append-only. */
@Repository
public class JournalEntryRepository {

    private final JdbcClient jdbc;

    public JournalEntryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(JournalEntry e) {
        jdbc.sql("""
                INSERT INTO journal_entries (id, transfer_id, account_id, direction, amount, currency, reverses_entry_id)
                VALUES (:id, :transferId, :accountId, :direction, :amount, :currency, :reversesEntryId)
                """)
                .param("id", e.id())
                .param("transferId", e.transferId())
                .param("accountId", e.accountId())
                .param("direction", e.direction().dbValue())
                .param("amount", e.amount())
                .param("currency", e.currency())
                .param("reversesEntryId", e.reversesEntryId())
                .update();
    }

    public List<JournalEntry> findByTransferId(String transferId) {
        return jdbc.sql("""
                SELECT id, transfer_id, account_id, direction, amount, currency, reverses_entry_id, created_at
                  FROM journal_entries
                 WHERE transfer_id = :transferId
                 ORDER BY id
                """)
                .param("transferId", transferId)
                .query((rs, rowNum) -> new JournalEntry(
                        rs.getString("id"),
                        rs.getString("transfer_id"),
                        rs.getString("account_id"),
                        Direction.fromDb(rs.getString("direction")),
                        rs.getLong("amount"),
                        rs.getString("currency"),
                        rs.getString("reverses_entry_id"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    /** balance = credits - debits, computed from the entries (the source of truth). */
    public long balanceOf(String accountId) {
        return jdbc.sql("""
                SELECT COALESCE(SUM(CASE direction WHEN 'credit' THEN amount ELSE -amount END), 0)
                  FROM journal_entries
                 WHERE account_id = :accountId
                """)
                .param("accountId", accountId)
                .query(Long.class)
                .single();
    }

    /** Global invariant: across all accounts, credits - debits must be exactly 0. */
    public long netOfAllEntries() {
        return jdbc.sql("""
                SELECT COALESCE(SUM(CASE direction WHEN 'credit' THEN amount ELSE -amount END), 0)
                  FROM journal_entries
                """)
                .query(Long.class)
                .single();
    }
}
