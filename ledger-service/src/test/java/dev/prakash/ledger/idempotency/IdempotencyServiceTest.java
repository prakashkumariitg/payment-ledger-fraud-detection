package dev.prakash.ledger.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.common.LedgerException;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Crash recovery, expiry and cleanup, tested directly against the service. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class IdempotencyServiceTest {

    private static final String OWNER = "test-client";

    @Autowired IdempotencyService idempotency;
    @Autowired IdempotencyRepository repo;
    @Autowired JdbcClient jdbc;

    private final AtomicInteger workRuns = new AtomicInteger();

    private StoredResponse run(String key, Object request) {
        return idempotency.execute(OWNER, key, "POST", "/test", request, 201, () -> {
            workRuns.incrementAndGet();
            return Map.of("run", workRuns.get());
        });
    }

    private void ageKey(String key, String column, String age) {
        jdbc.sql("UPDATE idempotency_keys SET " + column + " = now() - CAST(:age AS interval) WHERE key = :key")
                .param("age", age).param("key", key).update();
    }

    @Test
    void keyStuckInProgressIsTakenOverAfter30Seconds() {
        String key = UUID.randomUUID().toString();
        Map<String, String> request = Map.of("amount", "100");
        // Simulate a request that claimed the key, then crashed before committing its work.
        repo.tryInsert(OWNER, key, "POST", "/test", idempotency.fingerprint("POST", "/test", request));

        assertThatThrownBy(() -> run(key, request))                    // fresh claim: still in progress
                .extracting(e -> ((LedgerException) e).code()).isEqualTo("idempotency_request_in_progress");

        ageKey(key, "locked_at", "31 seconds");
        StoredResponse recovered = run(key, request);                   // stale: taken over and completed

        assertThat(recovered.status()).isEqualTo(201);
        assertThat(recovered.replayed()).isFalse();
        assertThat(run(key, request).replayed()).isTrue();
        assertThat(workRuns.get()).isEqualTo(1);
    }

    @Test
    void keysOlderThan24HoursActAsNew() {
        String key = UUID.randomUUID().toString();
        run(key, Map.of("amount", "100"));
        ageKey(key, "created_at", "25 hours");

        StoredResponse reused = run(key, Map.of("amount", "999"));      // different request: allowed after expiry

        assertThat(reused.status()).isEqualTo(201);
        assertThat(reused.replayed()).isFalse();
        assertThat(workRuns.get()).isEqualTo(2);
    }

    @Test
    void unexpectedErrorReleasesTheKeySoARetryReallyRetries() {
        String key = UUID.randomUUID().toString();
        assertThatThrownBy(() -> idempotency.execute(OWNER, key, "POST", "/test", Map.of(), 201, () -> {
            throw new IllegalStateException("database hiccup");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(run(key, Map.of()).replayed()).isFalse();
        assertThat(workRuns.get()).isEqualTo(1);
    }

    @Test
    void fingerprintIgnoresMapKeyOrder() {
        String a = idempotency.fingerprint("POST", "/test", new java.util.LinkedHashMap<>(Map.of("a", "1")) {{
            put("b", "2");
        }});
        java.util.LinkedHashMap<String, String> reversed = new java.util.LinkedHashMap<>();
        reversed.put("b", "2");
        reversed.put("a", "1");
        assertThat(idempotency.fingerprint("POST", "/test", reversed)).isEqualTo(a);
        assertThat(idempotency.fingerprint("POST", "/other", reversed)).isNotEqualTo(a);
    }

    @Test
    void purgeDeletesOnlyExpiredKeys() {
        String oldKey = UUID.randomUUID().toString();
        String newKey = UUID.randomUUID().toString();
        run(oldKey, Map.of());
        run(newKey, Map.of());
        ageKey(oldKey, "created_at", "25 hours");

        assertThat(idempotency.purgeExpired()).isGreaterThanOrEqualTo(1);
        assertThat(repo.find(OWNER, oldKey, IdempotencyService.TTL)).isEmpty();
        assertThat(repo.find(OWNER, newKey, IdempotencyService.TTL)).isPresent();
    }
}
