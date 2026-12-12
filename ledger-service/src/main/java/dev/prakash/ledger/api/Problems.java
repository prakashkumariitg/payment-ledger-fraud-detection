package dev.prakash.ledger.api;

import java.util.Map;

import dev.prakash.ledger.api.Dtos.Problem;

import org.springframework.http.HttpStatus;

/** Error code → HTTP status and RFC 9457 body, shared by the error handler and stored idempotent responses. */
public final class Problems {

    private static final Map<String, String> TITLES = Map.of(
            "validation_error", "Validation error",
            "not_found", "Not found",
            "insufficient_funds", "Insufficient funds",
            "currency_mismatch", "Currency mismatch",
            "same_account", "Same account",
            "account_not_active", "Account not active",
            "idempotency_request_in_progress", "Request in progress",
            "idempotency_key_reused", "Idempotency key reused");

    private Problems() {
    }

    /** 400 = malformed request; 404 = not found; 409 = same key still processing; 422 = business rule broken. */
    public static HttpStatus statusFor(String code) {
        return switch (code) {
            case "validation_error" -> HttpStatus.BAD_REQUEST;
            case "not_found" -> HttpStatus.NOT_FOUND;
            case "idempotency_request_in_progress" -> HttpStatus.CONFLICT;
            default -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
    }

    public static Problem of(String code, String detail) {
        return new Problem("https://errors.ledger.local/" + code, TITLES.getOrDefault(code, code),
                statusFor(code).value(), code, detail);
    }
}
