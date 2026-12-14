package dev.prakash.ledger.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The load test reconciles against this endpoint, so it must report what is really in the database. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class LedgerAuditEndpointTest {

    @Value("${local.server.port}") int port;
    @Autowired AccountService accounts;
    @Autowired PostingService posting;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;

    JsonNode audit() throws Exception {
        HttpResponse<String> r = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/ledgeraudit")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        return json.readTree(r.body());
    }

    @Test
    void reportsCountsThatMoveWithEachTransferAndFlagsABrokenBook() throws Exception {
        JsonNode before = audit();
        Account a = accounts.create("Audit A", "INR", AccountType.USER);
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, a.id(), 5_000, "INR", "fund"));
        JsonNode after = audit();
        assertThat(after.get("consistent").asBoolean()).isTrue();
        assertThat(after.get("transfers").asLong() - before.get("transfers").asLong()).isEqualTo(1);
        assertThat(after.get("journalEntries").asLong() - before.get("journalEntries").asLong()).isEqualTo(2);

        // Corrupt the books the way a lost update would show up: an entry changed after the fact. The table is
        // append-only for the application role, so this needs the trigger disabled for one statement.
        jdbc.sql("ALTER TABLE journal_entries DISABLE TRIGGER USER").update();
        try {
            jdbc.sql("UPDATE journal_entries SET amount = amount + 1 WHERE account_id = ? AND direction = 'credit'")
                    .param(a.id()).update();
            JsonNode broken = audit();
            assertThat(broken.get("consistent").asBoolean()).isFalse();
            assertThat(broken.get("violations").toString()).contains("does not sum to zero");
        } finally {
            jdbc.sql("UPDATE journal_entries SET amount = amount - 1 WHERE account_id = ? AND direction = 'credit'")
                    .param(a.id()).update();
            jdbc.sql("ALTER TABLE journal_entries ENABLE TRIGGER USER").update();
        }
        assertThat(audit().get("consistent").asBoolean()).isTrue();
    }
}
