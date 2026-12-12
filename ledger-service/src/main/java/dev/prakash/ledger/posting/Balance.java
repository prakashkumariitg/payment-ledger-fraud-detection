package dev.prakash.ledger.posting;

/** posted = money that moved (entries); pending = reserved by live holds; available = posted - pending. */
public record Balance(long posted, long pendingDebits) {

    public long available() {
        return posted - pendingDebits;
    }
}
