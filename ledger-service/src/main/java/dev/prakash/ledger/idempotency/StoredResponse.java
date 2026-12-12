package dev.prakash.ledger.idempotency;

import java.nio.charset.StandardCharsets;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** An HTTP response exactly as first sent: status code and raw JSON body. */
public record StoredResponse(int status, String body, boolean replayed) {

    private static final MediaType JSON = new MediaType("application", "json", StandardCharsets.UTF_8);
    private static final MediaType PROBLEM_JSON = new MediaType("application", "problem+json", StandardCharsets.UTF_8);

    public ResponseEntity<String> toResponseEntity() {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(status < 400 ? JSON : PROBLEM_JSON);
        if (replayed) {
            builder.header("Idempotent-Replayed", "true");
        }
        return builder.body(body);
    }
}
