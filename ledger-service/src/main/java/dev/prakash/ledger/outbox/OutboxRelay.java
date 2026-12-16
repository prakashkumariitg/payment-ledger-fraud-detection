package dev.prakash.ledger.outbox;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes outbox rows to Kafka, oldest first, then marks them published. Polling, not log-based CDC: ~100 lines
 * I can explain fully; the cost is up to one poll interval of delay (ADR 0011).
 *
 * <p>One batch = one transaction: lock up to {@value #BATCH} unpublished rows (SKIP LOCKED), send them all, wait for
 * every acknowledgement (acks=all), mark them published, commit. If any send fails, the transaction rolls back and
 * the rows stay unpublished for the next attempt. A crash after sending but before COMMIT re-sends the batch:
 * at-least-once, so consumers deduplicate on event_id.
 *
 * <p>Order: rows go out in id order and are keyed by transfer id (same key, same partition). A transfer's events
 * come from transactions serialized by its row lock, so a later event always has a higher id. With ONE relay that
 * keeps each transfer's events in order; two relays could interleave batches (a documented limitation).
 */
@Component
@ConditionalOnProperty(name = "ledger.outbox.relay.enabled", havingValue = "true")
public class OutboxRelay {

    static final int BATCH = 200;
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository outbox;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final String topic;
    private final Duration retention;
    private final Counter published;
    private final Counter failures;
    private volatile long lastFailureLog;

    public OutboxRelay(OutboxRepository outbox, KafkaTemplate<String, String> kafka, TransactionTemplate tx,
            MeterRegistry meters, @Value("${ledger.outbox.topic}") String topic,
            @Value("${ledger.outbox.retention:P7D}") Duration retention) {
        this.outbox = outbox;
        this.kafka = kafka;
        this.tx = tx;
        this.topic = topic;
        this.retention = retention;
        this.published = Counter.builder("ledger.outbox.published").register(meters);
        this.failures = Counter.builder("ledger.outbox.publish.failures").register(meters);
    }

    /** Three partitions: enough to show per-key ordering; replication 1 on a single local broker. */
    @Bean
    NewTopic ledgerTransfersTopic() {
        return new NewTopic(topic, 3, (short) 1);
    }

    @Scheduled(initialDelayString = "PT1S", fixedDelayString = "${ledger.outbox.relay.interval:PT0.1S}")
    public void drain() {
        try {
            while (publishBatch() == BATCH) {
                // a full batch means there may be more: keep going until a short batch
            }
        } catch (RuntimeException e) {
            failures.increment();
            long now = System.currentTimeMillis();
            if (now - lastFailureLog > 30_000) {      // Kafka down: one line per 30 s, not one per poll
                lastFailureLog = now;
                log.warn("outbox relay: publish failed, rows stay unpublished and will be retried: {}", e.toString());
            }
        }
    }

    /** Publishes one batch; returns how many rows it published. */
    public int publishBatch() {
        Integer n = tx.execute(status -> {
            List<OutboxRepository.Pending> rows = outbox.lockUnpublished(BATCH);
            if (rows.isEmpty()) {
                return 0;
            }
            List<CompletableFuture<SendResult<String, String>>> sends = rows.stream()
                    .map(r -> kafka.send(topic, r.key(), r.message())).toList();
            for (CompletableFuture<SendResult<String, String>> send : sends) {
                try {
                    send.get(15, TimeUnit.SECONDS);     // acknowledged by the broker (acks=all), or throw
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while publishing", e);
                } catch (Exception e) {
                    throw new IllegalStateException("publish failed", e);   // rollback: rows stay unpublished
                }
            }
            outbox.markPublished(rows.stream().map(OutboxRepository.Pending::id).toList());
            return rows.size();
        });
        published.increment(n);
        return n;
    }

    @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT1H")
    public void purge() {
        int deleted = outbox.deletePublishedBefore(retention);
        if (deleted > 0) {
            log.info("outbox: deleted {} events published more than {} ago", deleted, retention);
        }
    }
}
