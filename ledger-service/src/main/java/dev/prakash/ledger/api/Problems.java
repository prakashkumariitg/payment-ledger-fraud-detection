package dev.prakash.ledger.api;

import java.util.Map;

import dev.prakash.ledger.api.Dtos.Problem;

import org.springframework.http.HttpStatus;

/** Error code → HTTP status and RFC 9457 body, shared by the error handler and stored idempotent responses. */
public final class Problems {

    private static final Map<String, String> TITLES = Map.ofEntries(
            Map.entry("validation_error", "Validation error"),
            Map.entry("not_found", "Not found"),
            Map.entry("insufficient_funds", "Insufficient funds"),
            Map.entry("currency_mismatch", "Currency mismatch"),
            Map.entry("same_account", "Same account"),
            Map.entry("account_not_active", "Account not active"),
            Map.entry("transfer_not_held", "Transfer not held"),
            Map.entry("transfer_not_reversible", "Transfer not reversible"),
            Map.entry("already_reversed", "Already reversed"),
            Map.entry("idempotency_request_in_progress", "Request in progress"),
            Map.entry("idempotency_key_reused", "Idempotency key reused"),
            Map.entry("unauthorized", "Unauthorized"),
            Map.entry("insufficient_scope", "Insufficient scope"),
            Map.entry("transfer_not_disputable", "Transfer not disputable"),
            Map.entry("already_disputed", "Already disputed"),
            Map.entry("intent_not_awaiting_confirmation", "Intent not awaiting confirmation"));

    private Problems() {
    }

    /** 400 = malformed request; 404 = not found; 409 = same key still processing; 422 = business rule broken. */
    public static HttpStatus statusFor(String code) {
        return switch (code) {
            case "validation_error" -> HttpStatus.BAD_REQUEST;
            case "not_found" -> HttpStatus.NOT_FOUND;
            case "unauthorized" -> HttpStatus.UNAUTHORIZED;          // who are you?
            case "insufficient_scope" -> HttpStatus.FORBIDDEN;       // you may not
            case "idempotency_request_in_progress" -> HttpStatus.CONFLICT;
            default -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
    }

    public static Problem of(String code, String detail) {
        return new Problem("https://errors.ledger.local/" + code, TITLES.getOrDefault(code, code),
                statusFor(code).value(), code, detail);
    }
}
