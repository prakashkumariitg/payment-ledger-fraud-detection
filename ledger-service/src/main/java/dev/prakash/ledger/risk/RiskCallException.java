package dev.prakash.ledger.risk;

/** Why a call to the risk service didn't produce a decision. */
public class RiskCallException extends RuntimeException {

    public enum Kind {
        TIMEOUT,                // no answer in time
        UNREACHABLE,            // connection refused / couldn't connect / I/O error
        SERVER_ERROR,           // 5xx, including 503 "Redis down"
        BAD_RESPONSE,           // 200 but not a valid ScoreResponse
        REJECTED_OUR_REQUEST;   // 4xx: OUR request was wrong. A ledger bug, not a sick service.

        /** Signals that the risk service is unhealthy. Only these count against the circuit breaker. */
        public boolean countsAgainstBreaker() {
            return this != REJECTED_OUR_REQUEST;
        }
    }

    private final Kind kind;

    public RiskCallException(Kind kind, String message) {
        super(kind + ": " + message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
