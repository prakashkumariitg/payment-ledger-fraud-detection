package dev.prakash.ledger.account;

/** USER accounts belong to people and may not go negative; SYSTEM accounts (e.g. external funding) may. */
public enum AccountType {
    USER, SYSTEM;

    public String dbValue() {
        return name().toLowerCase();
    }

    public static AccountType fromDb(String value) {
        return valueOf(value.toUpperCase());
    }
}
