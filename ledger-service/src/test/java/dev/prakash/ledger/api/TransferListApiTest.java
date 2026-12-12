package dev.prakash.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.prakash.ledger.ScriptedRiskDecider;
import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.risk.RiskDecision;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Import;

import tools.jackson.databind.json.JsonMapper;

/** GET /v1/transfers: newest first, both directions, status filter, keyset paging, strict parameters. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@SuppressWarnings("unchecked")
class TransferListApiTest {

    @Value("${local.server.port}") int port;
    @Autowired JsonMapper json;
    @Autowired ScriptedRiskDecider risk;

    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void reset() {
        risk.reset();
    }

    private Map<String, Object> call(String method, String path, String body, int expectedStatus) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (method.equals("POST")) {
            b.header("Idempotency-Key", UUID.randomUUID().toString());
        }
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(expectedStatus);
        return json.readValue(r.body(), Map.class);
    }

    private String account() throws Exception {
        return (String) call("POST", "/v1/accounts", "{\"owner_name\":\"T\",\"currency\":\"INR\"}", 201).get("id");
    }

    private String transfer(String from, String to, long amount) throws Exception {
        return (String) call("POST", "/v1/transfers", """
                {"source_account_id":"%s","destination_account_id":"%s","amount":%d,"currency":"INR"}"""
                .formatted(from, to, amount), 201).get("id");
    }

    private List<String> ids(Map<String, Object> page) {
        return ((List<Map<String, Object>>) page.get("data")).stream().map(t -> (String) t.get("id")).toList();
    }

    @Test
    void listsSentAndReceivedNewestFirst() throws Exception {
        String asha = account();
        String ravi = account();
        String funding = transfer(Account.EXTERNAL_FUNDING_ID, asha, 100_000);   // received
        String rent = transfer(asha, ravi, 12_550);                              // sent
        String back = transfer(ravi, asha, 2_000);                               // received
        transfer(Account.EXTERNAL_FUNDING_ID, ravi, 5_000);                      // not Asha's

        Map<String, Object> page = call("GET", "/v1/transfers?account_id=" + asha, null, 200);
        assertThat(ids(page)).containsExactly(back, rent, funding);
        assertThat(page.get("has_more")).isEqualTo(false);
        Map<String, Object> first = ((List<Map<String, Object>>) page.get("data")).get(0);
        assertThat(first).containsKeys("source_account_id", "destination_account_id", "amount", "status", "risk",
                "created_at");                                                   // same shape as GET /{id}
    }

    @Test
    void pagingVisitsEveryTransferOnceEvenWhenNewOnesArriveMidway() throws Exception {
        String asha = account();
        String ravi = account();
        List<String> created = new ArrayList<>();
        created.add(transfer(Account.EXTERNAL_FUNDING_ID, asha, 1_000_000));
        for (int i = 0; i < 11; i++) {
            created.add(i % 2 == 0 ? transfer(asha, ravi, 100 + i) : transfer(ravi, asha, 50));
        }

        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        boolean more = true;
        while (more) {
            Map<String, Object> page = call("GET", "/v1/transfers?limit=5&account_id=" + asha
                    + (cursor == null ? "" : "&starting_after=" + cursor), null, 200);
            List<String> ids = ids(page);
            seen.addAll(ids);
            cursor = ids.get(ids.size() - 1);
            more = (boolean) page.get("has_more");
            if (++pages == 1) {
                transfer(asha, ravi, 1);       // arrives after page 1: newer, so it must not shift later pages
            }
        }
        assertThat(pages).isEqualTo(3);                                        // 5 + 5 + 2
        assertThat(seen).containsExactlyElementsOf(created.reversed());        // all, once, newest first
    }

    @Test
    void filtersByStatus() throws Exception {
        String asha = account();
        String ravi = account();
        transfer(Account.EXTERNAL_FUNDING_ID, asha, 100_000);
        risk.willReturn(new RiskDecision("hold", 0.83, "model", "lgbm-test",
                List.of(new RiskDecision.Reason("new_payee", "First transfer to this recipient."))));
        String held = transfer(asha, ravi, 12_550);
        risk.reset();
        transfer(asha, ravi, 1_000);

        Map<String, Object> page = call("GET", "/v1/transfers?status=held&account_id=" + asha, null, 200);
        assertThat(ids(page)).containsExactly(held);
        assertThat(ids(call("GET", "/v1/transfers?status=blocked&account_id=" + asha, null, 200))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"limit=0", "limit=101", "limit=abc", "status=pending", "starting_after=trf_123",
            "account_id=not-an-account"})
    void rejectsBadParametersWithValidationError(String query) throws Exception {
        Map<String, Object> problem = call("GET", "/v1/transfers?" + query, null, 400);
        assertThat(problem.get("code")).isEqualTo("validation_error");
    }

    @Test
    void unknownAccountGivesAnEmptyList() throws Exception {
        Map<String, Object> page = call("GET", "/v1/transfers?account_id=acc_01JFA000000000000000000999", null, 200);
        assertThat(ids(page)).isEmpty();
        assertThat(page.get("has_more")).isEqualTo(false);
    }
}
