package dev.prakash.ledger.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountRepository;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.audit.InvariantChecker;
import dev.prakash.ledger.outbox.OutboxRepository;
import dev.prakash.ledger.posting.JournalEntryRepository;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;
import dev.prakash.ledger.posting.Transfer;
import dev.prakash.ledger.posting.TransferRepository;
import dev.prakash.ledger.risk.CircuitBreaker.State;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * Fault injection: a fake risk service that can be told to answer, be slow, break, talk nonsense or not exist,
 * wired to the real posting code and a real Postgres. Every case must still produce a transfer.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ResilientRiskDeciderTest {

    enum Mode { HOLD, SLOW, ERROR_500, UNAVAILABLE_503, GARBAGE, BAD_REQUEST_400 }

    static final String HOLD_JSON = """
            {"transfer_id":"x","decision":"hold","score":0.83,"model_version":"lgbm-test","scored_in_ms":4.2,
             "reasons":[{"code":"velocity_5m_high","detail":"6 transfers from this account in the last 5 minutes."}]}""";

    @Autowired AccountService accountService;
    @Autowired AccountRepository accountRepository;
    @Autowired TransferRepository transfers;
    @Autowired JournalEntryRepository entries;
    @Autowired TransactionTemplate tx;
    @Autowired RulesRiskDecider rules;
    @Autowired InvariantChecker invariants;
    @Autowired JsonMapper json;
    @Autowired OutboxRepository outbox;

    HttpServer server;
    final AtomicReference<Mode> mode = new AtomicReference<>(Mode.HOLD);
    final AtomicReference<String> lastRequest = new AtomicReference<>();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final CircuitBreakerTest.TestClock clock = new CircuitBreakerTest.TestClock();
    Account asha;
    Account ravi;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/score", this::handle);
        server.createContext("/healthz", ex -> {
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        asha = accountService.create("Asha Verma", "INR", AccountType.USER);
        ravi = accountService.create("Ravi Kumar", "INR", AccountType.USER);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        assertThat(invariants.findViolations()).isEmpty();
    }

    private void handle(HttpExchange ex) throws IOException {
        lastRequest.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        Mode m = mode.get();
        if (m == Mode.SLOW) {
            sleep(200);
        }
        int status = switch (m) {
            case ERROR_500 -> 500;
            case UNAVAILABLE_503 -> 503;
            case BAD_REQUEST_400 -> 400;
            default -> 200;
        };
        String body = m == Mode.GARBAGE ? "<html>oops</html>" : status == 200 ? HOLD_JSON : "{\"code\":\"x\"}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try {
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
        } catch (IOException ignored) {
            // the client gave up (timeout): expected in the SLOW case
        }
        ex.close();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private ResilientRiskDecider decider(String url, int failures) {
        RiskServiceClient client = new RiskServiceClient(url, Duration.ofMillis(20), Duration.ofMillis(50), json);
        ResilientRiskDecider decider = new ResilientRiskDecider(client,
                new CircuitBreaker(failures, Duration.ofSeconds(5), clock), rules, meters);
        decider.warmUp();                                             // as the application does on startup
        return decider;
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private PostingService posting(RiskDecider decider) {
        return new PostingService(accountRepository, transfers, entries, decider, tx, Duration.ofHours(24), outbox);
    }

    private Transfer pay(PostingService posting, long amount) {
        return posting.post(new PostTransferCommand(asha.id(), ravi.id(), amount, "INR", "test")).transfer();
    }

    private double fallbacks(String reason) {
        var c = meters.find("ledger.risk.fallback").tag("reason", reason).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void theModelsHoldIsStoredWithItsReasonsAndTheRequestFollowsTheContract() throws Exception {
        PostingService posting = posting(decider(url(), 5));
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha.id(), 100_000, "INR", "deposit"));
        assertThat(lastRequest.get()).isNull();                       // deposits never reach the model

        Transfer t = pay(posting, 12_550);
        assertThat(t.status()).isEqualTo("held");
        assertThat(t.risk().source()).isEqualTo("model");
        assertThat(t.risk().modelVersion()).isEqualTo("lgbm-test");
        assertThat(t.risk().reasons()).extracting(RiskDecision.Reason::code).containsExactly("velocity_5m_high");

        @SuppressWarnings("unchecked")
        Map<String, Object> sent = json.readValue(lastRequest.get(), Map.class);
        assertThat(sent).containsOnlyKeys("transfer_id", "source_account_id", "destination_account_id", "amount",
                "currency", "requested_at");
        assertThat(sent.get("transfer_id")).isEqualTo(t.id());         // same id the transfer was stored under
        assertThat(sent.get("amount")).isEqualTo(12_550);
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"SLOW", "ERROR_500", "UNAVAILABLE_503", "GARBAGE", "BAD_REQUEST_400"})
    void everyKindOfFailureFallsBackToRulesAndThePaymentStillGoesThrough(Mode failure) {
        PostingService posting = posting(decider(url(), 5));
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha.id(), 100_000, "INR", "deposit"));
        mode.set(failure);
        long started = System.nanoTime();
        Transfer t = pay(posting, 5_000);
        long ms = (System.nanoTime() - started) / 1_000_000;
        assertThat(t.status()).isEqualTo("posted");                   // small, known pattern: rules approve
        assertThat(t.risk().source()).isEqualTo("rules_fallback");
        assertThat(ms).as("a slow risk service must not slow the payment much").isLessThan(1_000);
        String reason = switch (failure) {
            case SLOW -> "timeout";
            case ERROR_500, UNAVAILABLE_503 -> "server_error";
            case GARBAGE -> "bad_response";
            default -> "rejected_our_request";
        };
        assertThat(fallbacks(reason)).isEqualTo(1);
    }

    @Test
    void theRiskServiceBeingDownStillLetsPaymentsThroughAndRulesStillHoldRiskyOnes() throws IOException {
        server.stop(0);                                               // nothing listening on that port any more
        ResilientRiskDecider decider = decider(url(), 5);
        PostingService posting = posting(decider);
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha.id(), 1_00_000_00, "INR", "deposit"));
        Transfer small = pay(posting, 500_00);
        Transfer large = pay(posting, 25_000_00);                     // ₹25,000 to a payee paid before: approve
        Account stranger = accountService.create("Unknown", "INR", AccountType.USER);
        Transfer risky = posting.post(new PostTransferCommand(asha.id(), stranger.id(), 25_000_00, "INR", "?"))
                .transfer();                                          // ₹25,000 to someone never paid: hold
        assertThat(small.status()).isEqualTo("posted");
        assertThat(large.status()).isEqualTo("posted");
        assertThat(risky.status()).isEqualTo("held");
        assertThat(risky.risk().reasons()).extracting(RiskDecision.Reason::code).containsExactly("large_new_payee");
        assertThat(fallbacks("unreachable")).isEqualTo(3);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);   // for tearDown
        server.start();
    }

    @Test
    void afterRepeatedFailuresTheBreakerSkipsTheCallThenOneTrialClosesIt() {
        ResilientRiskDecider decider = decider(url(), 3);
        PostingService posting = posting(decider);
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha.id(), 100_000, "INR", "deposit"));
        mode.set(Mode.UNAVAILABLE_503);
        for (int i = 0; i < 3; i++) {
            pay(posting, 100);
        }
        assertThat(decider.breakerState()).isEqualTo(State.OPEN);

        lastRequest.set(null);
        Transfer whileOpen = pay(posting, 100);
        assertThat(lastRequest.get()).as("open breaker: no call made").isNull();
        assertThat(whileOpen.risk().source()).isEqualTo("rules_fallback");
        assertThat(fallbacks("circuit_open")).isEqualTo(1);

        mode.set(Mode.HOLD);                                          // the service recovers
        clock.advance(Duration.ofSeconds(5));
        Transfer trial = pay(posting, 100);
        assertThat(trial.risk().source()).isEqualTo("model");
        assertThat(decider.breakerState()).isEqualTo(State.CLOSED);
    }

    @Test
    void ourOwnBadRequestsDontOpenTheBreaker() {
        ResilientRiskDecider decider = decider(url(), 3);
        PostingService posting = posting(decider);
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha.id(), 100_000, "INR", "deposit"));
        mode.set(Mode.BAD_REQUEST_400);
        for (int i = 0; i < 5; i++) {
            pay(posting, 100);
        }
        assertThat(decider.breakerState()).isEqualTo(State.CLOSED);
        assertThat(fallbacks("rejected_our_request")).isEqualTo(5);
    }

    @Test
    void rulesHoldABurstOfTransfers() {
        PostingService posting = posting(decider("http://127.0.0.1:1", 100));   // always unreachable
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha.id(), 100_000, "INR", "deposit"));
        Transfer[] burst = new Transfer[4];
        for (int i = 0; i < 4; i++) {
            burst[i] = pay(posting, 1_000);
        }
        assertThat(burst[2].status()).isEqualTo("posted");              // 2 before it
        assertThat(burst[3].status()).isEqualTo("held");                // 3 in the last 5 minutes
        assertThat(burst[3].risk().reasons()).extracting(RiskDecision.Reason::code).containsExactly("velocity_5m_high");
    }
}
