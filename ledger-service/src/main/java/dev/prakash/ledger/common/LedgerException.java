package dev.prakash.ledger.common;

/**
 * A business-rule failure. {@link #code()} matches the stable error codes in the ledger API contract
 * (contracts/ledger-openapi.yaml), so the HTTP layer can turn it into an RFC 9457 problem response.
 */
public class LedgerException extends RuntimeException {

    private final String code;

    public LedgerException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static LedgerException validation(String message) {
        return new LedgerException("validation_error", message);
    }

    public static LedgerException notFound(String what, String id) {
        return new LedgerException("not_found", what + " " + id + " does not exist");
    }
}
