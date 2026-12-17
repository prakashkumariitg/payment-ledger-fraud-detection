package dev.prakash.ledger.payout;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Listens to the ledger's own outbox events: when a held reserve transfer is posted, voided or expired, its payout
 * continues at once. The event is only a wake-up call; the worker reads the transfer's real status. So duplicates
 * and reordering are harmless and no processed-events table is needed.
 */
@Component
@ConditionalOnProperty(name = "ledger.payouts.events.enabled", havingValue = "true")
class PayoutEvents {

    private final PayoutRepository payouts;
    private final JsonMapper json;

    PayoutEvents(PayoutRepository payouts, JsonMapper json) {
        this.payouts = payouts;
        this.json = json;
    }

    @KafkaListener(topics = "${ledger.outbox.topic}", groupId = "payout-saga")
    void on(String message) {
        JsonNode event = json.readTree(message);
        switch (event.get("type").asString()) {
            case "transfer.posted", "transfer.voided", "transfer.expired" ->
                payouts.wakeWaitingOn(event.get("data").get("transfer_id").asString());
            default -> { }
        }
    }
}
