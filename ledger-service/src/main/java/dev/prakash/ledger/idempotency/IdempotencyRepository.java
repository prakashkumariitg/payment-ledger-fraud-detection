package dev.prakash.ledger.idempotency;

import java.time.Duration;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for the idempotency_keys table. Every state change is a single conditional statement, so concurrent requests
 * can't both win: the database decides.
 */
@Repository
class IdempotencyRepository {

    private final JdbcClient jdbc;

    IdempotencyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Claims the key. The primary key (owner, key) guarantees exactly one concurrent caller gets true. */
    boolean tryInsert(String owner, String key, String method, String path, String hash) {
        return jdbc.sql("""
                INSERT INTO idempotency_keys (owner, key, request_method, request_path, request_hash, status, locked_at)
                VALUES (:owner, :key, :method, :path, :hash, 'in_progress', now())
                ON CONFLICT (owner, key) DO NOTHING
                """)
                .param("owner", owner).param("key", key).param("method", method).param("path", path)
                .param("hash", hash)
                .update() == 1;
    }

    Optional<IdempotencyRecord> find(String owner, String key, Duration ttl) {
        return jdbc.sql("""
                SELECT owner, key, request_hash, status, response_code, response_body,
                       created_at < now() - (:ttl * interval '1 second') AS expired
                  FROM idempotency_keys
                 WHERE owner = :owner AND key = :key
                """)
                .param("owner", owner).param("key", key).param("ttl", ttl.toSeconds())
                .query((rs, n) -> new IdempotencyRecord(
                        rs.getString("owner"),
                        rs.getString("key"),
                        rs.getString("request_hash"),
                        rs.getString("status"),
                        (Integer) rs.getObject("response_code"),
                        rs.getString("response_body"),
                        rs.getBoolean("expired")))
                .optional();
    }

    /** An expired key is reused as if new. Conditional, so only one concurrent caller succeeds. */
    boolean resetExpired(String owner, String key, String method, String path, String hash, Duration ttl) {
        return jdbc.sql("""
                UPDATE idempotency_keys
                   SET request_method = :method, request_path = :path, request_hash = :hash,
                       status = 'in_progress', response_code = NULL, response_body = NULL,
                       locked_at = now(), created_at = now()
                 WHERE owner = :owner AND key = :key
                   AND created_at < now() - (:ttl * interval '1 second')
                """)
                .param("owner", owner).param("key", key).param("method", method).param("path", path)
                .param("hash", hash).param("ttl", ttl.toSeconds())
                .update() == 1;
    }

    /**
     * Takes over a key stuck in_progress (its request crashed). Safe because the work runs in one transaction with
     * the completion: if the key is still in_progress, the work never committed. Compare-and-set: one winner.
     */
    boolean takeOverStale(String owner, String key, Duration staleAfter) {
        return jdbc.sql("""
                UPDATE idempotency_keys
                   SET locked_at = now()
                 WHERE owner = :owner AND key = :key AND status = 'in_progress'
                   AND locked_at < now() - (:stale * interval '1 second')
                """)
                .param("owner", owner).param("key", key).param("stale", staleAfter.toSeconds())
                .update() == 1;
    }

    void complete(String owner, String key, int responseCode, String responseBody) {
        jdbc.sql("""
                UPDATE idempotency_keys
                   SET status = 'completed', response_code = :code, response_body = :body, locked_at = NULL
                 WHERE owner = :owner AND key = :key
                """)
                .param("owner", owner).param("key", key).param("code", responseCode).param("body", responseBody)
                .update();
    }

    /** Releases a claimed key so the client can retry (malformed request or unexpected error). */
    void release(String owner, String key) {
        jdbc.sql("DELETE FROM idempotency_keys WHERE owner = :owner AND key = :key AND status = 'in_progress'")
                .param("owner", owner).param("key", key)
                .update();
    }

    int purgeExpired(Duration ttl) {
        return jdbc.sql("DELETE FROM idempotency_keys WHERE created_at < now() - (:ttl * interval '1 second')")
                .param("ttl", ttl.toSeconds())
                .update();
    }
}
