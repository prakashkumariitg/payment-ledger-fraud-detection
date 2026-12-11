package dev.prakash.ledger.api;

import java.util.Map;
import java.util.stream.Collectors;

import dev.prakash.ledger.api.Dtos.Problem;
import dev.prakash.ledger.common.LedgerException;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Turns errors into RFC 9457 problem responses with the stable codes from the contract.
 * 400 = the request itself is malformed; 404 = not found; 422 = valid request that breaks a business rule.
 */
@RestControllerAdvice
public class ProblemHandler {

    private static final MediaType PROBLEM_JSON = MediaType.parseMediaType("application/problem+json");

    private static final Map<String, String> TITLES = Map.of(
            "validation_error", "Validation error",
            "not_found", "Not found",
            "insufficient_funds", "Insufficient funds",
            "currency_mismatch", "Currency mismatch",
            "same_account", "Same account",
            "account_not_active", "Account not active",
            "idempotency_request_in_progress", "Request in progress",
            "idempotency_key_reused", "Idempotency key reused");

    @ExceptionHandler(LedgerException.class)
    ResponseEntity<Problem> ledger(LedgerException e) {
        HttpStatus status = switch (e.code()) {
            case "validation_error" -> HttpStatus.BAD_REQUEST;
            case "not_found" -> HttpStatus.NOT_FOUND;
            case "idempotency_request_in_progress" -> HttpStatus.CONFLICT;
            default -> HttpStatus.UNPROCESSABLE_CONTENT;   // business rule broken
        };
        return problem(status, e.code(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Problem> invalidBody(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(f -> snakeCase(f.getField()) + " " + f.getDefaultMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        return problem(HttpStatus.BAD_REQUEST, "validation_error", detail);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Problem> unreadable(HttpMessageNotReadableException e) {
        return problem(HttpStatus.BAD_REQUEST, "validation_error",
                "malformed JSON, unknown field, or wrong type (amount must be an integer number of paise)");
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<Problem> missingHeader(MissingRequestHeaderException e) {
        return problem(HttpStatus.BAD_REQUEST, "validation_error", e.getHeaderName() + " header is required");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<Problem> noRoute(NoResourceFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "not_found", "no such endpoint: /" + e.getResourcePath());
    }

    private static ResponseEntity<Problem> problem(HttpStatus status, String code, String detail) {
        Problem body = new Problem("https://errors.ledger.local/" + code, TITLES.getOrDefault(code, code),
                status.value(), code, detail);
        return ResponseEntity.status(status).contentType(PROBLEM_JSON).body(body);
    }

    private static String snakeCase(String camel) {
        return camel.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
    }
}
