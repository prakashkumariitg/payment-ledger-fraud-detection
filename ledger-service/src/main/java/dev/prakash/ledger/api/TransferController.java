package dev.prakash.ledger.api;

import java.net.URI;

import dev.prakash.ledger.api.Dtos.CreateTransferRequest;
import dev.prakash.ledger.api.Dtos.TransferResponse;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostedTransfer;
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

    public TransferController(PostingService posting) {
        this.posting = posting;
    }

    @PostMapping
    public ResponseEntity<TransferResponse> create(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateTransferRequest body) {
        IdempotencyKeys.validate(idempotencyKey);
        PostedTransfer result = posting.post(new PostTransferCommand(body.sourceAccountId(),
                body.destinationAccountId(), body.amount(), body.currency(), body.description(), body.metadata()));
        return ResponseEntity.created(URI.create("/v1/transfers/" + result.transfer().id()))
                .body(TransferResponse.from(result.transfer()));
    }

    @GetMapping("/{transferId}")
    public TransferResponse get(@PathVariable String transferId) {
        return TransferResponse.from(posting.get(transferId));
    }
}
