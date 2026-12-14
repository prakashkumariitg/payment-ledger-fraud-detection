package dev.prakash.ledger.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;

import dev.prakash.ledger.ScriptedRiskDecider;
import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import tools.jackson.databind.json.JsonMapper;

/**
 * The ledger's hop in a distributed trace: a payment arrives with a W3C traceparent; the ledger's spans must join
 * that trace, and its call to the risk service must forward it, so one trace runs from the caller to the score.
 * Spans go to an in-memory exporter instead of Jaeger.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = "management.tracing.export.otlp.enabled=false")     // no Jaeger needed: memory only
@AutoConfigureTracing                                                        // tests switch tracing off by default
@Import({TestcontainersConfiguration.class, TracingTest.InMemoryExport.class})
class TracingTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class InMemoryExport {
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    static final String CALLER_TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    static final String CALLER_SPAN = "00f067aa0ba902b7";
    static final String HOLD_JSON = """
            {"transfer_id":"x","decision":"hold","score":0.83,"model_version":"lgbm-test","scored_in_ms":4.2,
             "reasons":[{"code":"velocity_5m_high","detail":"6 transfers in 5 minutes."}]}""";

    @Value("${local.server.port}") int port;
    @Autowired InMemorySpanExporter spans;
    @Autowired SdkTracerProvider tracerProvider;
    @Autowired Tracer tracer;
    @Autowired Propagator propagator;
    @Autowired ScriptedRiskDecider scripted;
    @Autowired RulesRiskDecider rules;
    @Autowired AccountService accounts;
    @Autowired PostingService posting;
    @Autowired JsonMapper json;

    HttpServer riskService;
    final AtomicReference<String> receivedTraceparent = new AtomicReference<>();

    @BeforeEach
    void fakeRiskService() throws IOException {
        riskService = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        riskService.createContext("/v1/score", ex -> {
            receivedTraceparent.set(ex.getRequestHeaders().getFirst("traceparent"));
            ex.getRequestBody().readAllBytes();
            byte[] body = HOLD_JSON.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        riskService.start();
        RiskServiceClient client = new RiskServiceClient("http://127.0.0.1:" + riskService.getAddress().getPort(),
                Duration.ofMillis(200), Duration.ofMillis(500), json);
        scripted.delegateTo(new ResilientRiskDecider(client,
                new CircuitBreaker(5, Duration.ofSeconds(5), Clock.systemUTC()), rules, new SimpleMeterRegistry(),
                tracer, propagator));
    }

    @AfterEach
    void stop() {
        scripted.reset();
        riskService.stop(0);
    }

    /**
     * Spring ends the server span AFTER the response is written, so the client can see the 201 before the span is
     * finished. One flush right away passed on a laptop and failed in CI: wait for the span, with a deadline.
     */
    private List<SpanData> waitForServerSpan() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);
            List<SpanData> finished = spans.getFinishedSpanItems();
            if (finished.stream().anyMatch(s -> s.getKind() == SpanKind.SERVER) || System.nanoTime() > deadline) {
                return finished;
            }
            Thread.sleep(20);
        }
    }

    @Test
    void aPaymentsTraceRunsFromTheCallerThroughTheLedgerToTheRiskService() throws Exception {
        Account asha = accounts.create("Asha Verma", "INR", AccountType.USER);
        Account ravi = accounts.create("Ravi Kumar", "INR", AccountType.USER);
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha.id(), 100_000, "INR", "deposit"));
        tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);
        spans.reset();

        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/v1/transfers"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("traceparent", "00-" + CALLER_TRACE + "-" + CALLER_SPAN + "-01")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"source_account_id":"%s","destination_account_id":"%s","amount":12550,"currency":"INR"}
                        """.formatted(asha.id(), ravi.id())))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.body()).contains("\"held\"");

        // outgoing: the risk service received OUR trace id, with the ledger's client span as its parent
        assertThat(receivedTraceparent.get()).as("traceparent forwarded to the risk service").isNotNull();
        String[] sent = receivedTraceparent.get().split("-");
        assertThat(sent[1]).isEqualTo(CALLER_TRACE);

        List<SpanData> finished = waitForServerSpan();
        assertThat(finished).allSatisfy(s -> assertThat(s.getTraceId()).isEqualTo(CALLER_TRACE));

        // incoming: the ledger's server span is a child of the caller's span
        SpanData server = finished.stream().filter(s -> s.getKind() == SpanKind.SERVER).findFirst().orElseThrow();
        assertThat(server.getParentSpanId()).isEqualTo(CALLER_SPAN);

        SpanData decide = finished.stream().filter(s -> s.getName().equals("risk.decide")).findFirst().orElseThrow();
        assertThat(decide.getAttributes().get(AttributeKey.stringKey("risk.source"))).isEqualTo("model");
        assertThat(decide.getAttributes().get(AttributeKey.stringKey("risk.decision"))).isEqualTo("hold");

        SpanData call = finished.stream().filter(s -> s.getKind() == SpanKind.CLIENT).findFirst().orElseThrow();
        assertThat(call.getParentSpanId()).isEqualTo(decide.getSpanId());
        assertThat(sent[2]).isEqualTo(call.getSpanId());        // the risk service's parent = our client span
    }
}
