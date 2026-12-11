package dev.prakash.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;

import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Import;

import tools.jackson.databind.json.JsonMapper;

/** Calls the real server over HTTP and checks responses match the API contract. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ApiTest {

    @Value("${local.server.port}") int port;
    @Autowired JsonMapper json;

    private final HttpClient http = HttpClient.newHttpClient();

    record Reply(int status, String contentType, Map<String, Object> body, String location) {
    }

    @SuppressWarnings("unchecked")
    private Reply call(String method, String path, String body, boolean withKey) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (withKey) {
            req.header("Idempotency-Key", UUID.randomUUID().toString());
        }
        HttpResponse<String> res = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        Map<String, Object> parsed = res.body().isEmpty() ? Map.of() : json.readValue(res.body(), Map.class);
        return new Reply(res.statusCode(), res.headers().firstValue("Content-Type").orElse(""), parsed,
                res.headers().firstValue("Location").orElse(null));
    }

    private Reply post(String path, String body) throws Exception {
        return call("POST", path, body, true);
    }

    private String newAccount(String name) throws Exception {
        Reply r = post("/v1/accounts", "{\"owner_name\":\"" + name + "\",\"currency\":\"INR\"}");
        assertThat(r.status()).isEqualTo(201);
        return (String) r.body().get("id");
    }

    private Reply transfer(String from, String to, String amount) throws Exception {
        return post("/v1/transfers", """
                {"source_account_id":"%s","destination_account_id":"%s","amount":%s,"currency":"INR"}
                """.formatted(from, to, amount));
    }

    @Test
    void createAccountReturnsContractShape() throws Exception {
        Reply r = post("/v1/accounts", """
                {"owner_name":"Asha Verma","currency":"INR","metadata":{"city":"Guwahati"}}""");

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.body()).containsKeys("id", "owner_name", "currency", "status", "metadata", "created_at");
        assertThat((String) r.body().get("id")).matches("^acc_[0-9A-HJKMNP-TV-Z]{26}$");
        assertThat(r.body().get("status")).isEqualTo("active");
        assertThat(r.body().get("metadata")).isEqualTo(Map.of("city", "Guwahati"));
        assertThat(r.location()).isEqualTo("/v1/accounts/" + r.body().get("id"));
        assertThat(r.body()).doesNotContainKey("type");   // internal detail stays internal
    }

    @Test
    void depositTransferAndReadBalance() throws Exception {
        String asha = newAccount("Asha Verma");
        String ravi = newAccount("Ravi Kumar");

        Reply deposit = transfer(Account.EXTERNAL_FUNDING_ID, asha, "500000");   // ₹5,000
        assertThat(deposit.status()).isEqualTo(201);

        Reply t = transfer(asha, ravi, "12550");                                  // ₹125.50
        assertThat(t.status()).isEqualTo(201);
        assertThat(t.body().get("status")).isEqualTo("posted");
        assertThat((String) t.body().get("id")).startsWith("trf_");
        @SuppressWarnings("unchecked")
        Map<String, Object> risk = (Map<String, Object>) t.body().get("risk");
        assertThat(risk).containsEntry("decision", "approve").containsKey("score").containsKey("reasons");

        Reply fetched = call("GET", "/v1/transfers/" + t.body().get("id"), null, false);
        assertThat(fetched.status()).isEqualTo(200);
        assertThat(fetched.body().get("amount")).isEqualTo(12550);

        Reply balance = call("GET", "/v1/accounts/" + asha + "/balance", null, false);
        assertThat(balance.status()).isEqualTo(200);
        assertThat(balance.body()).containsEntry("posted", 487450).containsEntry("pending_debits", 0)
                .containsEntry("available", 487450).containsKey("as_of");
    }

    @Test
    void insufficientFundsIs422Problem() throws Exception {
        String asha = newAccount("Asha Verma");
        String ravi = newAccount("Ravi Kumar");

        Reply r = transfer(asha, ravi, "100");

        assertThat(r.status()).isEqualTo(422);
        assertThat(r.contentType()).startsWith("application/problem+json");
        assertThat(r.body()).containsEntry("code", "insufficient_funds")
                .containsEntry("type", "https://errors.ledger.local/insufficient_funds")
                .containsEntry("title", "Insufficient funds")
                .containsEntry("status", 422);
    }

    @Test
    void malformedRequestsAre400ValidationErrors() throws Exception {
        String asha = newAccount("Asha Verma");
        String ravi = newAccount("Ravi Kumar");
        String valid = "{\"source_account_id\":\"%s\",\"destination_account_id\":\"%s\",\"amount\":100,\"currency\":\"INR\"}"
                .formatted(asha, ravi);

        assertThat(call("POST", "/v1/transfers", valid, false).body())          // no Idempotency-Key
                .containsEntry("code", "validation_error").containsEntry("status", 400);
        assertThat(transfer(asha, ravi, "125.50").body())                      // decimal money
                .containsEntry("code", "validation_error");
        assertThat(post("/v1/transfers", valid.replace("}", ",\"hack\":true}")).status())   // unknown field
                .isEqualTo(400);
        Reply missingAmount = post("/v1/transfers", valid.replace("\"amount\":100,", ""));
        assertThat(missingAmount.status()).isEqualTo(400);
        assertThat((String) missingAmount.body().get("detail")).contains("amount");
        assertThat(post("/v1/transfers", "{not json").status()).isEqualTo(400);
    }

    @Test
    void businessRuleViolationsAre422AndUnknownIdsAre404() throws Exception {
        String asha = newAccount("Asha Verma");

        assertThat(transfer(asha, asha, "100").body())
                .containsEntry("code", "same_account").containsEntry("status", 422);
        assertThat(transfer(asha, "acc_01JF8Q3A1B2C3D4E5F6G7H8J9K", "100").body())
                .containsEntry("code", "not_found").containsEntry("status", 404);
        assertThat(call("GET", "/v1/accounts/acc_01JF8Q3A1B2C3D4E5F6G7H8J9K", null, false).status()).isEqualTo(404);
        assertThat(call("GET", "/v1/transfers/trf_01JF8R0P9Q8R7S6T5V4W3X2Y1Z", null, false).body())
                .containsEntry("code", "not_found");
    }
}
