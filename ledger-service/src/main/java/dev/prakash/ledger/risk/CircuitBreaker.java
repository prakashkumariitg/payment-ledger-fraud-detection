package dev.prakash.ledger.risk;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Stops calling a dependency that keeps failing, and lets it recover.
 *
 * <pre>
 *   CLOSED --(N failures in a row)--> OPEN --(cool-down passed)--> HALF_OPEN (one trial call)
 *   HALF_OPEN --trial succeeds--> CLOSED        HALF_OPEN --trial fails--> OPEN
 * </pre>
 *
 * <p>Methods are synchronized: each does a few field updates, so contention is negligible, and every state change
 * is easy to reason about. Only ONE caller gets the trial in HALF_OPEN; a flood of trials could knock a recovering
 * service over again. (At work I'd use Resilience4j; this is small enough to explain line by line.)
 */
public class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final int failureThreshold;
    private final Duration openFor;
    private final Clock clock;

    private State state = State.CLOSED;
    private int consecutiveFailures;
    private Instant openedAt;
    private boolean trialInFlight;

    public CircuitBreaker(int failureThreshold, Duration openFor, Clock clock) {
        this.failureThreshold = failureThreshold;
        this.openFor = openFor;
        this.clock = clock;
    }

    /** True if the caller may make the call now. In HALF_OPEN only the first caller is allowed (the trial). */
    public synchronized boolean allowRequest() {
        switch (state) {
            case CLOSED:
                return true;
            case OPEN:
                if (clock.instant().isBefore(openedAt.plus(openFor))) {
                    return false;                       // fail fast: go straight to the fallback
                }
                state = State.HALF_OPEN;
                trialInFlight = true;                   // this caller makes the trial
                return true;
            default:                                    // HALF_OPEN: only if no trial is in flight
                if (trialInFlight) {
                    return false;
                }
                trialInFlight = true;
                return true;
        }
    }

    public synchronized void onSuccess() {
        state = State.CLOSED;
        consecutiveFailures = 0;
        trialInFlight = false;
    }

    public synchronized void onFailure() {
        if (state == State.HALF_OPEN) {
            open();                                     // the trial failed: wait another cool-down
            return;
        }
        consecutiveFailures++;
        if (consecutiveFailures >= failureThreshold) {
            open();
        }
    }

    /**
     * The call ended in a way that says nothing about the dependency's health (e.g. it rejected OUR request with
     * 400). Neither a failure nor a success, but it frees the trial slot: otherwise a trial that ended this way
     * would leave the breaker stuck in HALF_OPEN with no one ever allowed to try again.
     */
    public synchronized void onIgnored() {
        trialInFlight = false;                          // in HALF_OPEN, the next caller may try
    }

    public synchronized State state() {
        return state;
    }

    private void open() {
        state = State.OPEN;
        openedAt = clock.instant();
        consecutiveFailures = 0;
        trialInFlight = false;
    }
}
