package dev.prakash.ledger.consumer;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ledger.consumer.enabled", havingValue = "true")
class ConsumerConfig {

    /**
     * A failed event is retried every second, forever, instead of being skipped (the default skips after 10 tries):
     * skipping would silently make the totals wrong. The cost: a poison message blocks its partition. None can come
     * from our own relay; a dead-letter topic would be the next step.
     */
    @Bean
    DefaultErrorHandler retryForever() {
        return new DefaultErrorHandler(new FixedBackOff(1000L, FixedBackOff.UNLIMITED_ATTEMPTS));
    }
}
