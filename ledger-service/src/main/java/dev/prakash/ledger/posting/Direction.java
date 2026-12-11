package dev.prakash.ledger.posting;

/** DEBIT takes money out of an account, CREDIT puts money in. balance = credits - debits. */
public enum Direction {
    DEBIT, CREDIT;

    public String dbValue() {
        return name().toLowerCase();
    }

    public static Direction fromDb(String value) {
        return valueOf(value.toUpperCase());
    }
}
