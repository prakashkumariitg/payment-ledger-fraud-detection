package dev.prakash.ledger.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import dev.prakash.ledger.risk.CircuitBreaker.State;

import org.junit.jupiter.api.Test;

/** The breaker's state machine, with a clock the test moves by hand. */
class CircuitBreakerTest {

    static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-12-23T10:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    private final TestClock clock = new TestClock();
    private final CircuitBreaker breaker = new CircuitBreaker(3, Duration.ofSeconds(5), clock);

    private void fail(int times) {
        for (int i = 0; i < times; i++) {
            assertThat(breaker.allowRequest()).isTrue();
            breaker.onFailure();
        }
    }

    @Test
    void opensAfterConsecutiveFailuresAndThenFailsFast() {
        fail(2);
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        fail(1);
        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(breaker.allowRequest()).isFalse();             // no call: straight to the fallback
        clock.advance(Duration.ofSeconds(4));
        assertThat(breaker.allowRequest()).isFalse();             // still cooling down
    }

    @Test
    void aSuccessResetsTheFailureCount() {
        fail(2);
        breaker.allowRequest();
        breaker.onSuccess();
        fail(2);
        assertThat(breaker.state()).isEqualTo(State.CLOSED);      // "in a row", not "in total"
    }

    @Test
    void afterTheCoolDownExactlyOneTrialIsAllowed() {
        fail(3);
        clock.advance(Duration.ofSeconds(5));
        assertThat(breaker.allowRequest()).isTrue();              // the trial
        assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
        assertThat(breaker.allowRequest()).isFalse();             // everyone else keeps using the fallback
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.allowRequest()).isTrue();
    }

    @Test
    void aFailedTrialReopensForAnotherCoolDown() {
        fail(3);
        clock.advance(Duration.ofSeconds(5));
        breaker.allowRequest();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(State.OPEN);
        clock.advance(Duration.ofSeconds(4));
        assertThat(breaker.allowRequest()).isFalse();
        clock.advance(Duration.ofSeconds(1));
        assertThat(breaker.allowRequest()).isTrue();
    }

    @Test
    void anIgnoredTrialFreesTheSlotInsteadOfStickingInHalfOpen() {
        fail(3);
        clock.advance(Duration.ofSeconds(5));
        breaker.allowRequest();
        breaker.onIgnored();                                      // e.g. the service rejected OUR request (400)
        assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
        assertThat(breaker.allowRequest()).isTrue();              // the next caller can try
    }

    @Test
    void manyThreadsAtTheEndOfTheCoolDownGetOnlyOneTrial() throws Exception {
        fail(3);
        clock.advance(Duration.ofSeconds(5));
        int threads = 50;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    start.await();
                    if (breaker.allowRequest()) {
                        allowed.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
        }
        assertThat(allowed.get()).isEqualTo(1);
    }
}
