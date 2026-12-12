package dev.prakash.ledger.api;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.api.Dtos.AccountResponse;
import dev.prakash.ledger.api.Dtos.BalanceResponse;
import dev.prakash.ledger.api.Dtos.CreateAccountRequest;
import dev.prakash.ledger.idempotency.IdempotencyService;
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

/** Thin HTTP layer: JSON in, call the service, JSON out. No business rules here. */
@RestController
@RequestMapping("/v1/accounts")
public class AccountController {

    private final AccountService accounts;
    private final PostingService posting;
    private final IdempotencyService idempotency;

    public AccountController(AccountService accounts, PostingService posting, IdempotencyService idempotency) {
        this.accounts = accounts;
        this.posting = posting;
        this.idempotency = idempotency;
    }

    @PostMapping
    public ResponseEntity<String> create(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateAccountRequest body) {
        IdempotencyKeys.validate(idempotencyKey);
        // The public API only creates user accounts. System accounts are created by migrations.
        return idempotency.execute(IdempotencyKeys.OWNER_UNTIL_AUTH, idempotencyKey, "POST", "/v1/accounts", body, 201,
                () -> AccountResponse.from(
                        accounts.create(body.ownerName(), body.currency(), AccountType.USER, body.metadata())))
                .toResponseEntity();
    }

    @GetMapping("/{accountId}")
    public AccountResponse get(@PathVariable String accountId) {
        return AccountResponse.from(accounts.get(accountId));
    }

    @GetMapping("/{accountId}/balance")
    public BalanceResponse balance(@PathVariable String accountId) {
        Account account = accounts.get(accountId);
        long posted = posting.balanceOf(account.id());
        long pendingDebits = 0;   // held transfers arrive on Fri 18 Dec
        return new BalanceResponse(account.id(), account.currency(), posted, pendingDebits, posted - pendingDebits,
                OffsetDateTime.now(ZoneOffset.UTC));
    }
}
