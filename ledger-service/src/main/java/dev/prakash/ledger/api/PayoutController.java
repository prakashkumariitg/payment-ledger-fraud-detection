package dev.prakash.ledger.api;

import dev.prakash.ledger.api.Dtos.CreatePayoutRequest;
import dev.prakash.ledger.api.Dtos.PayoutResponse;
import dev.prakash.ledger.common.LedgerException;
import dev.prakash.ledger.idempotency.IdempotencyService;
import dev.prakash.ledger.payout.Payout;
import dev.prakash.ledger.payout.PayoutRepository;
import dev.prakash.ledger.payout.PayoutSaga;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Payouts to an outside bank. 202: accepted, the saga runs after the response; poll GET for the outcome. */
@RestController
@RequestMapping("/v1/payouts")
public class PayoutController {

    private final PayoutSaga saga;
    private final PayoutRepository payouts;
    private final IdempotencyService idempotency;

    public PayoutController(PayoutSaga saga, PayoutRepository payouts, IdempotencyService idempotency) {
        this.saga = saga;
        this.payouts = payouts;
        this.idempotency = idempotency;
    }

    @PostMapping
    public ResponseEntity<String> create(
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody CreatePayoutRequest body) {
        IdempotencyKeys.validate(idempotencyKey);
        return idempotency.execute(IdempotencyKeys.OWNER_UNTIL_AUTH, idempotencyKey, "POST", "/v1/payouts", body, 202,
                () -> response(saga.create(body.sourceAccountId(), body.amount(), body.currency(), body.bankAccount())))
                .toResponseEntity();
    }

    @GetMapping("/{payoutId}")
    public PayoutResponse get(@PathVariable String payoutId) {
        return response(payouts.find(payoutId).orElseThrow(() -> LedgerException.notFound("payout", payoutId)));
    }

    private PayoutResponse response(Payout p) {
        return PayoutResponse.from(p, payouts.steps(p.id()));
    }
}
