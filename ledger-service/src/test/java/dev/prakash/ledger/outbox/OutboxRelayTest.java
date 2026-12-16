package dev.prakash.ledger.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The relay's contract, with the broker replaced by a stub: a row is marked published only after the broker
 * acknowledged it; if any send in a batch fails, the whole batch stays unpublished and is sent again later.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OutboxRelayTest {

    @Autowired OutboxRepository outbox;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcClient jdbc;
    @Autowired AccountService accounts;
    @Autowired PostingService posting;

    @SuppressWarnings("unchecked")
    final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    OutboxRelay relay;

    @BeforeEach
    void setUp() {
        relay = new OutboxRelay(outbox, kafka, tx, new SimpleMeterRegistry(), "ledger.transfers", Duration.ofDays(7));
        when(kafka.send(eq("ledger.transfers"), anyString(), anyString()))   // tests below re-stub this
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        while (relay.publishBatch() > 0) {   // start from an empty queue: publish whatever other test classes left
        }
        assertThat(unpublished()).isZero();
        Account a = accounts.create("A", "INR", AccountType.USER);
        Account b = accounts.create("B", "INR", AccountType.USER);
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, a.id(), 10_000, "INR", "funding"));
        posting.post(new PostTransferCommand(a.id(), b.id(), 1_000, "INR", "one"));
        posting.post(new PostTransferCommand(a.id(), b.id(), 2_000, "INR", "two"));
    }

    @Test
    void acknowledgedSendsAreMarkedPublishedInIdOrderKeyedByTransfer() {
        List<String> keys = new ArrayList<>();
        when(kafka.send(eq("ledger.transfers"), anyString(), anyString())).thenAnswer(call -> {
            keys.add(call.getArgument(1));
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });

        assertThat(relay.publishBatch()).isEqualTo(3);

        assertThat(unpublished()).isZero();
        assertThat(keys).containsExactlyElementsOf(jdbc.sql(
                "SELECT aggregate_id FROM outbox ORDER BY id DESC LIMIT 3").query(String.class).list().reversed());
    }

    @Test
    void aFailedSendLeavesTheWholeBatchUnpublished() {
        AtomicInteger n = new AtomicInteger();
        when(kafka.send(eq("ledger.transfers"), anyString(), anyString())).thenAnswer(call ->
                n.incrementAndGet() == 2                 // the first send succeeds, the second times out
                        ? CompletableFuture.failedFuture(new TimeoutException("broker unreachable"))
                        : CompletableFuture.completedFuture(mock(SendResult.class)));

        assertThatThrownBy(() -> relay.publishBatch()).hasMessageContaining("publish failed");

        assertThat(unpublished()).isEqualTo(3);           // including the one that did get through: sent again later
    }

    @Test
    void aSendThatNeverAnswersIsNotTreatedAsDelivered() {
        when(kafka.send(eq("ledger.transfers"), anyString(), anyString())).thenReturn(new CompletableFuture<>());

        assertThatThrownBy(() -> relay.publishBatch()).hasMessageContaining("publish failed");   // after 15 s

        assertThat(unpublished()).isEqualTo(3);
    }

    private long unpublished() {
        return jdbc.sql("SELECT COUNT(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single();
    }
}
