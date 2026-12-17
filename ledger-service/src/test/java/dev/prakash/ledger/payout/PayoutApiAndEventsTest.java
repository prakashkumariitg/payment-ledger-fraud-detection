package dev.prakash.ledger.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import dev.prakash.ledger.ScriptedRiskDecider;
import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.audit.InvariantChecker;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;
import dev.prakash.ledger.risk.RiskDecision;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.redpanda.RedpandaContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The whole thing as deployed: HTTP request in, worker threads, outbox relay, a real broker, HTTP bank. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {"ledger.outbox.relay.enabled=true",
        "ledger.payouts.events.enabled=true", "ledger.payouts.workers.enabled=true"})
@Import({TestcontainersConfiguration.class, PayoutApiAndEventsTest.Broker.class})
class PayoutApiAndEventsTest {

    static final FakeBank BANK = new FakeBank();

    @TestConfiguration(proxyBeanMethods = false)
    static class Broker {
        @Bean
        @ServiceConnection
        RedpandaContainer redpanda() {
            return new RedpandaContainer("docker.redpanda.com/redpandadata/redpanda:v26.3.2");
        }
    }

    @DynamicPropertySource
    static void bank(DynamicPropertyRegistry r) {
        r.add("ledger.bank.url", BANK::url);
    }

    @Value("${local.server.port}") int port;
    @Autowired JsonMapper json;
    @Autowired PostingService posting;
    @Autowired AccountService accounts;
    @Autowired ScriptedRiskDecider risk;
    @Autowired InvariantChecker audit;

    private final HttpClient http = HttpClient.newHttpClient();
    String asha;

    @BeforeEach
    void setUp() {
        BANK.reset();
        asha = accounts.create("Asha", "INR", AccountType.USER).id();
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha, 200_000, "INR", "funding"));
    }

    @AfterEach
    void tearDown() {
        risk.reset();
        assertThat(audit.findViolations()).isEmpty();
    }

    @Test
    void isAcceptedThenCompletesAndARepeatedRequestIsTheSamePayout() throws Exception {
        String key = UUID.randomUUID().toString();
        HttpResponse<String> first = post("/v1/payouts", body(asha, 100_000), key);
        HttpResponse<String> repeat = post("/v1/payouts", body(asha, 100_000), key);

        assertThat(first.statusCode()).isEqualTo(202);
        JsonNode created = json.readTree(first.body());
        assertThat(created.get("status").asString()).isEqualTo("processing");
        assertThat(created.get("fee").asLong()).isEqualTo(500);
        assertThat(repeat.statusCode()).isEqualTo(202);
        assertThat(json.readTree(repeat.body()).get("id")).isEqualTo(created.get("id"));

        JsonNode done = awaitStatus(created.get("id").asString(), "completed");
        assertThat(done.get("transfers").propertyNames()).containsExactly("reserve", "fee", "settle");
        assertThat(posting.balanceOf(asha)).isEqualTo(99_500);
        assertThat(BANK.moneySent).hasSize(1);
    }

    /** Without the event, the saga would look again only after a minute (REVIEW_CHECK). */
    @Test
    void approvingAHeldPayoutWakesItThroughTheOutboxEvent() throws Exception {
        risk.willReturn(new RiskDecision("hold", 0.8, "model", "lgbm-test", List.of()));
        String id = json.readTree(post("/v1/payouts", body(asha, 100_000), null).body()).get("id").asString();
        JsonNode held = awaitStatus(id, "awaiting_review");

        posting.postHeld(held.get("transfers").get("reserve").asString());

        awaitStatus(id, "completed");                             // waits 30 s at most
    }

    @Test
    void badRequestsAreRefused() throws Exception {
        assertThat(post("/v1/payouts", body(asha, 0), null).statusCode()).isEqualTo(400);
        assertThat(post("/v1/payouts", body(Account.EXTERNAL_FUNDING_ID, 100), null).statusCode()).isEqualTo(400);
        assertThat(post("/v1/payouts", body("acc_01JF8Q2Z7X3M9K4T6V5B1N0C2D", 100), null).statusCode()).isEqualTo(404);
        assertThat(get("/v1/payouts/pay_nope").statusCode()).isEqualTo(404);
        // Nobody can take money out of clearing, or park it there, with an ordinary transfer.
        for (String internal : List.of(Account.PAYOUT_CLEARING_ID, Account.PAYOUT_FEES_ID)) {
            assertThat(post("/v1/transfers", transfer(internal, asha), null).statusCode()).isEqualTo(400);
            assertThat(post("/v1/transfers", transfer(asha, internal), null).statusCode()).isEqualTo(400);
        }
    }

    private JsonNode awaitStatus(String id, String status) {
        return await().atMost(Duration.ofSeconds(30)).until(() -> json.readTree(get("/v1/payouts/" + id).body()),
                p -> status.equals(p.get("status").asString()));
    }

    private static String body(String source, long amount) {
        return "{\"source_account_id\":\"%s\",\"bank_account\":\"HDFC-0042\",\"amount\":%d,\"currency\":\"INR\"}"
                .formatted(source, amount);
    }

    private static String transfer(String from, String to) {
        return "{\"source_account_id\":\"%s\",\"destination_account_id\":\"%s\",\"amount\":100,\"currency\":\"INR\"}"
                .formatted(from, to);
    }

    private HttpResponse<String> post(String path, String body, String key) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key == null ? UUID.randomUUID().toString() : key)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
