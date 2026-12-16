package dev.prakash.ledger.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import dev.prakash.ledger.ScriptedRiskDecider;
import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;
import dev.prakash.ledger.risk.RiskDecision;

import io.micrometer.core.instrument.MeterRegistry;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.redpanda.RedpandaContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox end to end, against a real broker (Redpanda): relay on, example consumer on. The consumer's per-account
 * totals are compared with the ledger's own balances, so a lost or double-counted event would show.
 */
@SpringBootTest(properties = {"ledger.outbox.relay.enabled=true", "ledger.consumer.enabled=true",
        "ledger.outbox.relay.interval=PT0.05S"})
@Import({TestcontainersConfiguration.class, OutboxKafkaTest.Broker.class})
class OutboxKafkaTest {

    static final RiskDecision HOLD = new RiskDecision("hold", 0.8, "model", "lgbm-test", List.of());
    static final RiskDecision BLOCK = new RiskDecision("block", 0.97, "model", "lgbm-test", List.of());
    static final Duration WAIT = Duration.ofSeconds(60);

    @TestConfiguration(proxyBeanMethods = false)
    static class Broker {
        @Bean
        @ServiceConnection
        RedpandaContainer redpanda() {
            return new RedpandaContainer("docker.redpanda.com/redpandadata/redpanda:v26.3.2");
        }
    }

    @Autowired AccountService accounts;
    @Autowired PostingService posting;
    @Autowired ScriptedRiskDecider risk;
    @Autowired JdbcClient jdbc;
    @Autowired MeterRegistry meters;
    @Autowired RedpandaContainer redpanda;
    @Autowired JsonMapper json;

    @AfterEach
    void tearDown() {
        risk.reset();
    }

    @Test
    void everyEventArrivesOnceInOrderAndTheConsumersTotalsEqualTheLedgersBalances() {
        List<Account> users = traffic(40);

        awaitAllDeliveredAndProcessed();
        assertConsumerTotalsEqualLedgerBalances(users);
        assertEachTransfersEventsAreInAValidOrder();
    }

    @Test
    void reSendingEverythingAfterACrashBeforeMarkingChangesNothing() {
        List<Account> users = traffic(20);
        awaitAllDeliveredAndProcessed();
        long processed = count("SELECT COUNT(*) FROM consumer_processed_events");
        double duplicatesBefore = duplicates();

        // The state a relay crash leaves behind after sending but before COMMIT: sent, but not marked published.
        long events = jdbc.sql("UPDATE outbox SET published_at = NULL").update();

        await().atMost(WAIT).until(() -> duplicates() - duplicatesBefore >= events);   // every one delivered again
        assertThat(count("SELECT COUNT(*) FROM consumer_processed_events")).isEqualTo(processed);
        assertConsumerTotalsEqualLedgerBalances(users);
    }

    /**
     * Payments don't depend on Kafka, and events written during an outage arrive after it. Note what this does NOT
     * prove: that a relay which stops waiting for acknowledgements would lose events. A paused container's kernel
     * still accepts the producer's bytes, so "timed out" sends were in fact written once it resumed (a timeout is
     * not a failure). That contract is tested directly in OutboxRelayTest.
     */
    @Test
    void paymentsKeepWorkingWhileTheBrokerIsDownAndTheirEventsArriveAfter() {
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(redpanda.getContainerId()).exec();
        List<Account> users;
        try {
            users = traffic(15);                         // every payment succeeds: the ledger doesn't need Kafka
            await().pollDelay(Duration.ofSeconds(3)).atMost(WAIT)
                    .until(() -> count("SELECT COUNT(*) FROM outbox WHERE published_at IS NULL") >= 15);
        } finally {
            docker.unpauseContainerCmd(redpanda.getContainerId()).exec();
        }
        awaitAllDeliveredAndProcessed();
        assertConsumerTotalsEqualLedgerBalances(users);
    }

    /** Four funded users and {@code n} transfers among them: approved, held then posted / voided / expired, blocked. */
    private List<Account> traffic(int n) {
        List<Account> users = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Account a = accounts.create("User " + i, "INR", AccountType.USER);
            posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, a.id(), 1_000_000, "INR", "funding"));
            users.add(a);
        }
        for (int i = 0; i < n; i++) {
            Account from = users.get(i % 4);
            Account to = users.get((i + 1) % 4);
            risk.willReturn(i % 5 == 1 ? HOLD : i % 5 == 4 ? BLOCK : RiskDecision.approve("model"));
            String id = posting.post(new PostTransferCommand(from.id(), to.id(), 1_000 + i, "INR", "t" + i))
                    .transfer().id();
            if (i % 5 == 1) {
                switch (i % 3) {
                    case 0 -> posting.postHeld(id);
                    case 1 -> posting.voidHeld(id);
                    default -> {
                        jdbc.sql("UPDATE transfers SET hold_expires_at = now() - interval '1 second' WHERE id = :id")
                                .param("id", id).update();
                        posting.expireDueHolds();
                    }
                }
            }
        }
        risk.reset();
        return users;
    }

    private void awaitAllDeliveredAndProcessed() {
        await().atMost(WAIT).until(() -> count("SELECT COUNT(*) FROM outbox WHERE published_at IS NULL") == 0
                && count("SELECT COUNT(*) FROM outbox o WHERE NOT EXISTS "
                        + "(SELECT 1 FROM consumer_processed_events p WHERE p.event_id = o.event_id)") == 0);
    }

    /** credited - debited, built only from events, must equal the balance the ledger computes from journal entries. */
    private void assertConsumerTotalsEqualLedgerBalances(List<Account> users) {
        for (String id : concat(users)) {
            long fromEvents = jdbc.sql("SELECT credited - debited FROM consumer_account_activity WHERE account_id = :a")
                    .param("a", id).query(Long.class).single();
            assertThat(fromEvents).as("account %s", id).isEqualTo(posting.balanceOf(id));
        }
    }

    private void assertEachTransfersEventsAreInAValidOrder() {
        Map<String, List<String>> byTransfer = new HashMap<>();
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, redpanda.getBootstrapServers());
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "order-check-" + UUID.randomUUID());
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = new KafkaConsumer<>(p, new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of("ledger.transfers"));
            long events = count("SELECT COUNT(*) FROM outbox");
            Set<String> seen = new java.util.HashSet<>();   // first delivery only: another test re-sends everything
            long deadline = System.currentTimeMillis() + WAIT.toMillis();
            while (seen.size() < events && System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                    JsonNode e = json.readTree(r.value());
                    if (seen.add(e.get("event_id").asString())) {
                        byTransfer.computeIfAbsent(r.key(), k -> new ArrayList<>()).add(e.get("type").asString());
                    }
                }
            }
            assertThat(seen).hasSize((int) events);
        }
        Set<List<String>> valid = Set.of(List.of("transfer.posted"), List.of("transfer.blocked"),
                List.of("transfer.held"), List.of("transfer.held", "transfer.posted"),
                List.of("transfer.held", "transfer.voided"), List.of("transfer.held", "transfer.expired"));
        assertThat(byTransfer).isNotEmpty();
        byTransfer.forEach((transfer, types) -> assertThat(valid).as("events of %s: %s", transfer, types)
                .contains(types));
    }

    private List<String> concat(List<Account> users) {
        List<String> ids = new ArrayList<>(users.stream().map(Account::id).toList());
        ids.add(Account.EXTERNAL_FUNDING_ID);
        return ids;
    }

    private double duplicates() {
        var c = meters.find("ledger.consumer.events").tag("result", "duplicate").counter();
        return c == null ? 0 : c.count();
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }
}
