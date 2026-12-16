package dev.prakash.ledger.consumer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Example consumer of the ledger's transfer events: keeps per-account activity (events seen, paise credited and
 * debited). It exists to prove delivery: its totals must equal the ledger's own balances.
 *
 * <p>Idempotent: in ONE database transaction it inserts the event id into consumer_processed_events (ON CONFLICT DO
 * NOTHING) and, only if that inserted a row, applies the event. A duplicate (relay re-send, or this consumer
 * re-reading after a crash before committing its offset) inserts 0 rows and changes nothing.
 *
 * <p>Order of commits: database first, Kafka offset second (ack mode RECORD, after the listener returns). Crash in
 * between: the event comes again and is skipped as a duplicate. The other order could lose it.
 */
@Component
@ConditionalOnProperty(name = "ledger.consumer.enabled", havingValue = "true")
public class AccountActivityConsumer {

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Counter applied;
    private final Counter duplicates;

    public AccountActivityConsumer(JdbcClient jdbc, JsonMapper json, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.json = json;
        this.applied = Counter.builder("ledger.consumer.events").tag("result", "applied").register(meters);
        this.duplicates = Counter.builder("ledger.consumer.events").tag("result", "duplicate").register(meters);
    }

    @KafkaListener(topics = "${ledger.outbox.topic}", groupId = "account-activity")
    @Transactional
    public void on(String message) {
        JsonNode event = json.readTree(message);
        String eventId = event.get("event_id").asString();
        int fresh = jdbc.sql("INSERT INTO consumer_processed_events (event_id) VALUES (CAST(:id AS uuid)) "
                + "ON CONFLICT DO NOTHING").param("id", eventId).update();
        if (fresh == 0) {
            duplicates.increment();
            return;
        }
        JsonNode data = event.get("data");
        boolean posted = "transfer.posted".equals(event.get("type").asString());
        long amount = posted ? data.get("amount").asLong() : 0;
        touch(data.get("source_account_id").asString(), 0, amount);
        touch(data.get("destination_account_id").asString(), amount, 0);
        applied.increment();
    }

    private void touch(String accountId, long credited, long debited) {
        jdbc.sql("""
                INSERT INTO consumer_account_activity (account_id, events, credited, debited)
                VALUES (:a, 1, :c, :d)
                ON CONFLICT (account_id) DO UPDATE SET events = consumer_account_activity.events + 1,
                    credited = consumer_account_activity.credited + :c,
                    debited = consumer_account_activity.debited + :d, updated_at = now()
                """).param("a", accountId).param("c", credited).param("d", debited).update();
    }
}
