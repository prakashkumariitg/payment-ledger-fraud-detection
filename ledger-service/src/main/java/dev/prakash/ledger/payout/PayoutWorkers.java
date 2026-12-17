package dev.prakash.ledger.payout;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Threads that run due payouts. Their own threads, not @Scheduled: a bank call may take 2 s and would hold up the
 * outbox relay and hold expiry, which share Spring's single scheduler thread.
 */
@Component
@ConditionalOnProperty(name = "ledger.payouts.workers.enabled", havingValue = "true")
class PayoutWorkers implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PayoutWorkers.class);

    private final PayoutSaga saga;
    private final int workers;
    private final Duration idle;
    private volatile boolean running;
    private ExecutorService pool;

    PayoutWorkers(PayoutSaga saga, @Value("${ledger.payouts.workers.count}") int workers,
            @Value("${ledger.payouts.workers.idle}") Duration idle) {
        this.saga = saga;
        this.workers = workers;
        this.idle = idle;
    }

    @Override
    public void start() {
        running = true;
        pool = Executors.newFixedThreadPool(workers, Thread.ofPlatform().daemon().name("payout-", 0).factory());
        for (int i = 0; i < workers; i++) {
            pool.submit(this::loop);
        }
    }

    private void loop() {
        while (running) {
            boolean worked = false;
            try {
                worked = saga.runOneDue();
            } catch (RuntimeException e) {                 // e.g. the database is down: the payouts wait there
                log.warn("payout worker: {}", e.toString());
            }
            if (!worked) {
                try {
                    Thread.sleep(idle);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /** Lets the current step finish. If it can't, the payout's lease runs out and another worker continues it. */
    @Override
    public void stop() {
        running = false;
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
