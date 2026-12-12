package dev.prakash.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.prakash.ledger.ScriptedRiskDecider;
import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.risk.RiskDecision;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Import;

import tools.jackson.databind.json.JsonMapper;

/** Held transfers over HTTP: create with a hold decision, read the balance, post / void with idempotency. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class HoldsApiTest {

    @Value("${local.server.port}") int port;
    @Autowired JsonMapper json;
    @Autowired ScriptedRiskDecider risk;

    private final HttpClient http = HttpClient.newHttpClient();

    record Reply(int status, String body, boolean replayed, Map<String, Object> map) {
    }

    @AfterEach
    void reset() {
        risk.reset();
    }

    @SuppressWarnings("unchecked")
    private Reply send(String method, String path, String body, String key) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            b.header("Idempotency-Key", key);
        }
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(r.statusCode(), r.body(), r.headers().firstValue("Idempotent-Replayed").isPresent(),
                json.readValue(r.body(), Map.class));
    }

    private String key() {
        return UUID.randomUUID().toString();
    }

    private String account() throws Exception {
        return (String) send("POST", "/v1/accounts", "{\"owner_name\":\"T\",\"currency\":\"INR\"}", key()).map().get("id");
    }

    private Reply transfer(String from, String to, long amount) throws Exception {
        return send("POST", "/v1/transfers", """
                {"source_account_id":"%s","destination_account_id":"%s","amount":%d,"currency":"INR"}"""
                .formatted(from, to, amount), key());
    }

    @Test
    @SuppressWarnings("unchecked")
    void heldTransferLifecycleOverHttp() throws Exception {
        String asha = account();
        String ravi = account();
        transfer(Account.EXTERNAL_FUNDING_ID, asha, 100_000);

        risk.willReturn(new RiskDecision("hold", 0.83, "model", "lgbm-test",
                List.of(new RiskDecision.Reason("new_payee", "First transfer to this recipient."))));
        Reply held = transfer(asha, ravi, 12_550);
        risk.reset();

        assertThat(held.status()).isEqualTo(201);
        assertThat(held.map()).containsEntry("status", "held");
        assertThat(held.map().get("hold_expires_at")).isNotNull();
        Map<String, Object> riskJson = (Map<String, Object>) held.map().get("risk");
        assertThat(riskJson).containsEntry("decision", "hold").containsEntry("score", 0.83)
                .containsEntry("source", "model");
        assertThat((List<Map<String, Object>>) riskJson.get("reasons"))
                .containsExactly(Map.of("code", "new_payee", "detail", "First transfer to this recipient."));

        Reply balance = send("GET", "/v1/accounts/" + asha + "/balance", null, null);
        assertThat(balance.map()).containsEntry("posted", 100_000).containsEntry("pending_debits", 12_550)
                .containsEntry("available", 87_450);

        String id = (String) held.map().get("id");
        String postKey = key();
        Reply posted = send("POST", "/v1/transfers/" + id + "/post", null, postKey);
        assertThat(posted.status()).isEqualTo(200);
        assertThat(posted.map()).containsEntry("status", "posted");

        Reply replay = send("POST", "/v1/transfers/" + id + "/post", null, postKey);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.body()).isEqualTo(posted.body());

        Reply voidAfterPost = send("POST", "/v1/transfers/" + id + "/void", null, key());
        assertThat(voidAfterPost.status()).isEqualTo(422);
        assertThat(voidAfterPost.map()).containsEntry("code", "transfer_not_held");

        assertThat(send("GET", "/v1/accounts/" + asha + "/balance", null, null).map())
                .containsEntry("posted", 87_450).containsEntry("pending_debits", 0);
    }

    @Test
    void voidAndErrorsOverHttp() throws Exception {
        String asha = account();
        String ravi = account();
        transfer(Account.EXTERNAL_FUNDING_ID, asha, 100_000);
        risk.willReturn(new RiskDecision("hold", 0.7, "model", null, List.of()));
        String id = (String) transfer(asha, ravi, 5_000).map().get("id");
        risk.reset();

        assertThat(send("POST", "/v1/transfers/" + id + "/void", null, null).status()).isEqualTo(400);   // no key
        Reply voided = send("POST", "/v1/transfers/" + id + "/void", null, key());
        assertThat(voided.status()).isEqualTo(200);
        assertThat(voided.map()).containsEntry("status", "voided");
        assertThat(send("POST", "/v1/transfers/trf_01JF8R0P9Q8R7S6T5V4W3X2Y1Z/post", null, key()).status())
                .isEqualTo(404);

        risk.willReturn(new RiskDecision("block", 0.99, "model", null, List.of()));
        Reply blocked = transfer(asha, ravi, 1_000);
        assertThat(blocked.status()).isEqualTo(201);                 // the request succeeded; status says what happened
        assertThat(blocked.map()).containsEntry("status", "blocked");
    }
}
