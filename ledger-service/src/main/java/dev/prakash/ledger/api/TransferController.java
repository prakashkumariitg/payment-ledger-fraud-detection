package dev.prakash.ledger.api;

import dev.prakash.ledger.api.Dtos.CreateTransferRequest;
import dev.prakash.ledger.api.Dtos.TransferResponse;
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

    @GetMapping("/{transferId}")
    public TransferResponse get(@PathVariable String transferId) {
        return TransferResponse.from(posting.get(transferId));
    }
}
