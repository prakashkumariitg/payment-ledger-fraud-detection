package dev.prakash.ledger.intent;

import java.time.OffsetDateTime;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

import dev.prakash.ledger.common.LedgerException;
import dev.prakash.ledger.idempotency.IdempotencyService;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * /v1/action-intents and /v1/disputes, as in the platform contract. Auth runs first: 401 (who are you?) then 403
 * (you may not), and only then the request itself. Writes are idempotent per credential and Idempotency-Key.
 */
@RestController
public class IntentController {

    public record CreateIntentRequest(String type, Params params) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Params(String transferId, String reason, String details) {
    }

    public record IntentResponse(String id, String type, Params params, String status, String summary,
            Map<String, String> result, OffsetDateTime createdAt, OffsetDateTime expiresAt) {

        static IntentResponse from(IntentService.Intent i) {
            return new IntentResponse(i.id(), i.type(), new Params(i.transferId(), i.reason(), i.details()),
                    i.status(), i.summary(), i.disputeId() == null ? null : Map.of("dispute_id", i.disputeId()),
                    i.createdAt(), i.expiresAt());
        }
    }

    private final TokenAuth auth;
    private final IntentService intents;
    private final IdempotencyService idempotency;

    public IntentController(TokenAuth auth, IntentService intents, IdempotencyService idempotency) {
        this.auth = auth;
        this.intents = intents;
        this.idempotency = idempotency;
    }

    @PostMapping("/v1/action-intents")
    public ResponseEntity<String> create(@RequestHeader(value = "Authorization", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody CreateIntentRequest body) {
        Principal p = auth.require(token, "intents:create");
        validateKey(key);
        if (!"create_dispute".equals(body.type()) || body.params() == null || body.params().transferId() == null) {
            throw LedgerException.validation("type must be create_dispute, with params.transfer_id and params.reason");
        }
        return idempotency.execute(owner(p), key, "POST", "/v1/action-intents", body, 201,
                () -> IntentResponse.from(intents.create(p, body.params().transferId(), body.params().reason(),
                        body.params().details()))).toResponseEntity();
    }

    @GetMapping("/v1/action-intents/{id}")
    public IntentResponse get(@RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return IntentResponse.from(intents.get(auth.require(token, "intents:create"), id));
    }

    /** Human only: needs intents:confirm, which the agent's token never has. */
    @PostMapping("/v1/action-intents/{id}/confirm")
    public ResponseEntity<String> confirm(@RequestHeader(value = "Authorization", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @PathVariable String id) {
        Principal p = auth.require(token, "intents:confirm");
        validateKey(key);
        return idempotency.execute(owner(p), key, "POST", "/v1/action-intents/" + id + "/confirm", Map.of(), 200,
                () -> IntentResponse.from(intents.confirm(p, id))).toResponseEntity();
    }

    @PostMapping("/v1/action-intents/{id}/cancel")
    public ResponseEntity<String> cancel(@RequestHeader(value = "Authorization", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @PathVariable String id) {
        Principal p = auth.require(token, "intents:create");
        validateKey(key);
        return idempotency.execute(owner(p), key, "POST", "/v1/action-intents/" + id + "/cancel", Map.of(), 200,
                () -> IntentResponse.from(intents.cancel(p, id))).toResponseEntity();
    }

    @GetMapping("/v1/disputes/{id}")
    public IntentService.Dispute dispute(@RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return intents.dispute(auth.require(token, "ledger:read"), id);
    }

    /** Keys are per credential: the agent and the human can't replay each other's responses. */
    private static String owner(Principal p) {
        return "token:" + p.name();
    }

    private static void validateKey(String key) {
        if (key == null || key.length() < 8 || key.length() > 255) {
            throw LedgerException.validation("Idempotency-Key header must be 8-255 characters");
        }
    }
}
