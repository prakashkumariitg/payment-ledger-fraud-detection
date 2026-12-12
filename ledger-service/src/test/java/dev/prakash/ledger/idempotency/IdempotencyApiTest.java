package dev.prakash.ledger.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.json.JsonMapper;

/** Idempotency-Key behaviour over real HTTP, including 100 simultaneous duplicates. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class IdempotencyApiTest {

    @Value("${local.server.port}") int port;
    @Autowired JsonMapper json;
    @Autowired JdbcClient jdbc;

    private final HttpClient http = HttpClient.newHttpClient();

    record Reply(int status, String body, boolean replayed) {
        @SuppressWarnings("unchecked")
        Map<String, Object> map(JsonMapper json) {
            return json.readValue(body, Map.class);
        }
    }

    private Reply post(String path, String key, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        return new Reply(res.statusCode(), res.body(),
                "true".equals(res.headers().firstValue("Idempotent-Replayed").orElse(null)));
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private String newAccount() throws Exception {
        Reply r = post("/v1/accounts", key(), "{\"owner_name\":\"Test User\",\"currency\":\"INR\"}");
        assertThat(r.status()).isEqualTo(201);
        return (String) r.map(json).get("id");
    }

    private static String transferBody(String from, String to, long amount, String description) {
        return """
                {"source_account_id":"%s","destination_account_id":"%s","amount":%d,"currency":"INR","description":"%s"}"""
                .formatted(from, to, amount, description);
    }

    private void deposit(String account, long amount) throws Exception {
        assertThat(post("/v1/transfers", key(), transferBody(Account.EXTERNAL_FUNDING_ID, account, amount, "deposit"))
                .status()).isEqualTo(201);
    }

    private long transfersWithDescription(String description) {
        return jdbc.sql("SELECT COUNT(*) FROM transfers WHERE description = :d").param("d", description)
                .query(Long.class).single();
    }

    private long balance(String account) {
        return jdbc.sql("""
                SELECT COALESCE(SUM(CASE direction WHEN 'credit' THEN amount ELSE -amount END), 0)
                  FROM journal_entries WHERE account_id = :a""").param("a", account).query(Long.class).single();
    }

    @Test
    void retryWithSameKeyReplaysByteIdenticalResponseAndMovesMoneyOnce() throws Exception {
        String asha = newAccount();
        String ravi = newAccount();
        deposit(asha, 100_000);
        String description = "rent-" + UUID.randomUUID();
        String key = key();

        Reply first = post("/v1/transfers", key, transferBody(asha, ravi, 12_550, description));
        Reply retry = post("/v1/transfers", key, transferBody(asha, ravi, 12_550, description));

        assertThat(first.status()).isEqualTo(201);
        assertThat(first.replayed()).isFalse();
        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.replayed()).isTrue();
        assertThat(retry.body()).isEqualTo(first.body());              // byte-identical
        assertThat(transfersWithDescription(description)).isEqualTo(1);
        assertThat(balance(asha)).isEqualTo(100_000 - 12_550);         // debited once
    }

    @Test
    void hundredSimultaneousDuplicatesProduceExactlyOneTransfer() throws Exception {
        String asha = newAccount();
        String ravi = newAccount();
        deposit(asha, 1_000_000);
        String description = "dup-" + UUID.randomUUID();
        String key = key();
        String body = transferBody(asha, ravi, 10_000, description);

        ExecutorService pool = Executors.newFixedThreadPool(100);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Reply>> futures = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return post("/v1/transfers", key, body);
            }));
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        List<Reply> replies = new ArrayList<>();
        for (Future<Reply> f : futures) {
            replies.add(f.get());
        }
        List<Reply> created = replies.stream().filter(r -> r.status() == 201).toList();
        long inProgress = replies.stream().filter(r -> r.status() == 409).count();
        long replayed = created.stream().filter(Reply::replayed).count();

        System.out.printf("%n>>> 100 simultaneous requests, same key: %d x 201 (%d original + %d replays), "
                + "%d x 409 in progress, transfers created: %d%n%n", created.size(), created.size() - replayed,
                replayed, inProgress, transfersWithDescription(description));

        assertThat(transfersWithDescription(description)).isEqualTo(1);               // exactly one posting
        assertThat(balance(asha)).isEqualTo(1_000_000 - 10_000);
        assertThat(created.size() + inProgress).isEqualTo(100);                         // nothing else
        assertThat(created.size() - replayed).isEqualTo(1);                             // one original
        assertThat(created).allSatisfy(r -> assertThat(r.body()).isEqualTo(created.getFirst().body()));

        Reply later = post("/v1/transfers", key, body);                                 // a retry after it settles
        assertThat(later.status()).isEqualTo(201);
        assertThat(later.replayed()).isTrue();
        assertThat(later.body()).isEqualTo(created.getFirst().body());
    }

    @Test
    void sameKeyWithDifferentRequestIsRejected() throws Exception {
        String asha = newAccount();
        String ravi = newAccount();
        deposit(asha, 100_000);
        String key = key();
        assertThat(post("/v1/transfers", key, transferBody(asha, ravi, 100, "a")).status()).isEqualTo(201);

        Reply differentAmount = post("/v1/transfers", key, transferBody(asha, ravi, 200, "a"));
        Reply differentEndpoint = post("/v1/accounts", key, "{\"owner_name\":\"X\",\"currency\":\"INR\"}");

        assertThat(differentAmount.status()).isEqualTo(422);
        assertThat(differentAmount.map(json)).containsEntry("code", "idempotency_key_reused");
        assertThat(differentEndpoint.map(json)).containsEntry("code", "idempotency_key_reused");
        assertThat(balance(asha)).isEqualTo(100_000 - 100);
    }

    @Test
    void businessFailureIsStoredAndReplayedEvenAfterDeposit() throws Exception {
        String asha = newAccount();
        String ravi = newAccount();
        String key = key();
        String body = transferBody(asha, ravi, 5_000, "too-much");

        Reply first = post("/v1/transfers", key, body);
        assertThat(first.status()).isEqualTo(422);
        assertThat(first.map(json)).containsEntry("code", "insufficient_funds");

        deposit(asha, 100_000);
        Reply retry = post("/v1/transfers", key, body);

        assertThat(retry.status()).isEqualTo(422);          // same request, same answer
        assertThat(retry.replayed()).isTrue();
        assertThat(retry.body()).isEqualTo(first.body());
        assertThat(post("/v1/transfers", key(), body).status()).isEqualTo(201);   // a new key really retries
    }

    @Test
    void malformedRequestDoesNotUseUpTheKey() throws Exception {
        String asha = newAccount();
        String ravi = newAccount();
        deposit(asha, 100_000);
        String key = key();

        Reply bad = post("/v1/transfers", key, transferBody(asha, ravi, 100, "x").replace("\"INR\"", "\"USD\""));
        assertThat(bad.status()).isEqualTo(400);

        Reply fixed = post("/v1/transfers", key, transferBody(asha, ravi, 100, "x"));
        assertThat(fixed.status()).isEqualTo(201);
        assertThat(fixed.replayed()).isFalse();
    }

    @Test
    void createAccountIsIdempotentToo() throws Exception {
        String key = key();
        Reply first = post("/v1/accounts", key, "{\"owner_name\":\"Meena Iyer\",\"currency\":\"INR\"}");
        Reply retry = post("/v1/accounts", key, "{\"owner_name\":\"Meena Iyer\",\"currency\":\"INR\"}");

        assertThat(retry.replayed()).isTrue();
        assertThat(retry.map(json).get("id")).isEqualTo(first.map(json).get("id"));   // one account, not two
    }
}
