package dev.prakash.ledger.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.function.Supplier;

import dev.prakash.ledger.api.Problems;
import dev.prakash.ledger.common.LedgerException;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs a request at most once per (owner, Idempotency-Key) and replays the stored response on retries.
 *
 * <p>Phase 1, claim: INSERT ... ON CONFLICT DO NOTHING. The unique key picks exactly one winner among concurrent
 * duplicates; the others get a replay (finished) or 409 (still running).
 *
 * <p>Phase 2, work: the business work and "mark completed with this response" run in ONE transaction, so a crash
 * can never leave money moved without a stored response.
 *
 * <p>What is stored (Stripe's rules): successes and business-rule failures (404/422). Malformed requests (400) and
 * unexpected errors release the key, because nothing happened and the client should be able to retry.
 */
@Service
public class IdempotencyService {

    static final Duration TTL = Duration.ofHours(24);
    static final Duration STALE_AFTER = Duration.ofSeconds(30);

    private final IdempotencyRepository repo;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final JsonMapper canonicalJson;

    public IdempotencyService(IdempotencyRepository repo, TransactionTemplate tx, JsonMapper json) {
        this.repo = repo;
        this.tx = tx;
        this.json = json;
        // For fingerprints only: map keys sorted, so {"a":1,"b":2} and {"b":2,"a":1} count as the same request.
        this.canonicalJson = json.rebuild().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    }

    public StoredResponse execute(String owner, String key, String method, String path, Object request,
            int successStatus, Supplier<Object> work) {
        String hash = fingerprint(method, path, request);

        Optional<StoredResponse> replay = claim(owner, key, method, path, hash);
        if (replay.isPresent()) {
            return replay.get();
        }

        try {
            return tx.execute(status -> {
                String body = json.writeValueAsString(work.get());
                repo.complete(owner, key, successStatus, body);   // same transaction as the work
                return new StoredResponse(successStatus, body, false);
            });
        } catch (LedgerException e) {
            HttpStatus status = Problems.statusFor(e.code());
            if (status == HttpStatus.BAD_REQUEST) {
                repo.release(owner, key);
                throw e;
            }
            // The work ran and gave a definite answer (e.g. insufficient_funds): store it, so retries get the same.
            String body = json.writeValueAsString(Problems.of(e.code(), e.getMessage()));
            repo.complete(owner, key, status.value(), body);
            return new StoredResponse(status.value(), body, false);
        } catch (RuntimeException e) {
            repo.release(owner, key);
            throw e;
        }
    }

    /** Returns empty if this caller now owns the key and must do the work, or the stored response to replay. */
    private Optional<StoredResponse> claim(String owner, String key, String method, String path, String hash) {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (repo.tryInsert(owner, key, method, path, hash)) {
                return Optional.empty();
            }
            Optional<IdempotencyRecord> found = repo.find(owner, key, TTL);
            if (found.isEmpty()) {
                continue;   // released by its owner a moment ago: try to claim again
            }
            IdempotencyRecord rec = found.get();
            if (rec.expired()) {
                if (repo.resetExpired(owner, key, method, path, hash, TTL)) {
                    return Optional.empty();
                }
                continue;
            }
            if (!rec.requestHash().equals(hash)) {
                throw new LedgerException("idempotency_key_reused",
                        "this Idempotency-Key was already used for a different request");
            }
            if (rec.isCompleted()) {
                return Optional.of(new StoredResponse(rec.responseCode(), rec.responseBody(), true));
            }
            if (repo.takeOverStale(owner, key, STALE_AFTER)) {
                return Optional.empty();
            }
            throw new LedgerException("idempotency_request_in_progress",
                    "a request with this Idempotency-Key is still being processed; retry shortly");
        }
        throw new LedgerException("idempotency_request_in_progress",
                "a request with this Idempotency-Key is still being processed; retry shortly");
    }

    /** SHA-256 of method, path and the request body in canonical JSON. */
    public String fingerprint(String method, String path, Object request) {
        String canonical = method + "\n" + path + "\n" + canonicalJson.writeValueAsString(request);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    /** Deletes keys older than 24 hours. Called hourly by {@link IdempotencyPurger}. */
    public int purgeExpired() {
        return repo.purgeExpired(TTL);
    }
}
