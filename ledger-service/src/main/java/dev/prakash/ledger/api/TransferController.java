package dev.prakash.ledger.api;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import dev.prakash.ledger.api.Dtos.CreateTransferRequest;
import dev.prakash.ledger.api.Dtos.TransferListResponse;
import dev.prakash.ledger.api.Dtos.TransferResponse;
import dev.prakash.ledger.common.LedgerException;
import dev.prakash.ledger.idempotency.IdempotencyService;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/transfers")
public class TransferController {

    private final PostingService posting;
    private final IdempotencyService idempotency;

    public TransferController(PostingService posting, IdempotencyService idempotency) {
        this.posting = posting;
        this.idempotency = idempotency;
    }

    @PostMapping
    public ResponseEntity<String> create(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateTransferRequest body) {
        IdempotencyKeys.validate(idempotencyKey);
        return idempotency.execute(IdempotencyKeys.OWNER_UNTIL_AUTH, idempotencyKey, "POST", "/v1/transfers", body, 201,
                () -> TransferResponse.from(posting.post(new PostTransferCommand(body.sourceAccountId(),
                        body.destinationAccountId(), body.amount(), body.currency(), body.description(),
                        body.metadata())).transfer()))
                .toResponseEntity();
    }

    /** Fraud reviewer approves a held transfer. (Scope ledger:review once auth exists.) */
    @PostMapping("/{transferId}/post")
    public ResponseEntity<String> postHeld(
            @RequestHeader("Idempotency-Key") String idempotencyKey, @PathVariable String transferId) {
        IdempotencyKeys.validate(idempotencyKey);
        return idempotency.execute(IdempotencyKeys.OWNER_UNTIL_AUTH, idempotencyKey, "POST",
                "/v1/transfers/" + transferId + "/post", Map.of(), 200,
                () -> TransferResponse.from(posting.postHeld(transferId).transfer()))
                .toResponseEntity();
    }

    /** Fraud reviewer rejects a held transfer: the reserved funds are released. */
    @PostMapping("/{transferId}/void")
    public ResponseEntity<String> voidHeld(
            @RequestHeader("Idempotency-Key") String idempotencyKey, @PathVariable String transferId) {
        IdempotencyKeys.validate(idempotencyKey);
        return idempotency.execute(IdempotencyKeys.OWNER_UNTIL_AUTH, idempotencyKey, "POST",
                "/v1/transfers/" + transferId + "/void", Map.of(), 200,
                () -> TransferResponse.from(posting.voidHeld(transferId).transfer()))
                .toResponseEntity();
    }

    private static final Set<String> STATUSES = Set.of("posted", "held", "voided", "expired", "blocked");
    private static final Pattern ACCOUNT_ID = Pattern.compile("^acc_[0-9A-HJKMNP-TV-Z]{26}$");
    private static final Pattern TRANSFER_ID = Pattern.compile("^trf_[0-9A-HJKMNP-TV-Z]{26}$");

    /** Newest first, keyset-paged with starting_after (the last id of the previous page). */
    @GetMapping
    public TransferListResponse list(
            @RequestParam(name = "account_id", required = false) String accountId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String limit,
            @RequestParam(name = "starting_after", required = false) String startingAfter) {
        if (accountId != null && !ACCOUNT_ID.matcher(accountId).matches()) {
            throw LedgerException.validation("account_id must be an account id (acc_ + 26 characters)");
        }
        if (status != null && !STATUSES.contains(status)) {
            throw LedgerException.validation("status must be one of " + new TreeSet<>(STATUSES));
        }
        if (startingAfter != null && !TRANSFER_ID.matcher(startingAfter).matches()) {
            throw LedgerException.validation("starting_after must be a transfer id from a previous page");
        }
        int size = parseLimit(limit);
        var page = posting.list(accountId, status, startingAfter, size);
        return new TransferListResponse(page.data().stream().map(TransferResponse::from).toList(), page.hasMore());
    }

    private static int parseLimit(String limit) {
        if (limit == null) {
            return 20;
        }
        try {
            int n = Integer.parseInt(limit);
            if (n >= 1 && n <= 100) {
                return n;
            }
        } catch (NumberFormatException ignored) {
            // falls through to the validation error
        }
        throw LedgerException.validation("limit must be an integer from 1 to 100");
    }

    @GetMapping("/{transferId}")
    public TransferResponse get(@PathVariable String transferId) {
        return TransferResponse.from(posting.get(transferId));
    }
}
