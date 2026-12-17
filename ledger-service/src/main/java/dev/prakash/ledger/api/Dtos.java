package dev.prakash.ledger.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.payout.Payout;
import dev.prakash.ledger.posting.Transfer;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * JSON shapes of the public API, matching contracts/ledger-openapi.yaml. Field names become snake_case
 * (spring.jackson.property-naming-strategy). Kept separate from internal records so the API stays stable when
 * internals change, and so we expose exactly the fields we choose (e.g. never the account's internal type).
 */
public final class Dtos {

    private Dtos() {
    }

    public record CreateAccountRequest(
            @NotBlank @Size(max = 200) String ownerName,
            @NotNull String currency,
            Map<String, String> metadata,
            @Pattern(regexp = "^usr_[a-z0-9_]{1,40}$", message = "must look like usr_asha") String ownerId) {
    }

    public record CreateTransferRequest(
            @NotBlank String sourceAccountId,
            @NotBlank String destinationAccountId,
            @NotNull @Positive Long amount,
            @NotNull String currency,
            @Size(max = 500) String description,
            Map<String, String> metadata) {
    }

    public record CreatePayoutRequest(
            @NotBlank String sourceAccountId,
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9-]{4,34}$", message = "must be 4-34 letters, digits or dashes")
            String bankAccount,
            @NotNull @Positive Long amount,
            @NotNull String currency) {
    }

    /** {@code status} is for customers; {@code step} says exactly where the saga is. */
    public record PayoutResponse(
            String id, String sourceAccountId, String bankAccount, long amount, long fee, String currency,
            String status, String step, String failureCode, Map<String, String> transfers,
            OffsetDateTime createdAt, OffsetDateTime updatedAt) {

        static PayoutResponse from(Payout p, Map<String, String> transfers) {
            String status = switch (p.state()) {
                case COMPLETED, FAILED, AWAITING_REVIEW -> p.state().db();
                default -> "processing";
            };
            return new PayoutResponse(p.id(), p.sourceAccountId(), p.bankAccount(), p.amount(), p.fee(), p.currency(),
                    status, p.state().db(), p.failureCode(), transfers, p.createdAt(), p.updatedAt());
        }
    }

    public record AccountResponse(
            String id, String ownerName, String currency, String status, Map<String, String> metadata,
            OffsetDateTime createdAt) {

        static AccountResponse from(Account a) {
            return new AccountResponse(a.id(), a.ownerName(), a.currency(), a.status(), a.metadata(), a.createdAt());
        }
    }

    public record BalanceResponse(
            String accountId, String currency, long posted, long pendingDebits, long available,
            OffsetDateTime asOf) {
    }

    public record RiskReason(String code, String detail) {
    }

    public record RiskAssessment(
            String decision, Double score, String source, String modelVersion, List<RiskReason> reasons) {
    }

    public record TransferResponse(
            String id, String sourceAccountId, String destinationAccountId, long amount, String currency,
            String status, String description, RiskAssessment risk, OffsetDateTime holdExpiresAt,
            Map<String, String> metadata, OffsetDateTime createdAt, OffsetDateTime updatedAt) {

        static TransferResponse from(Transfer t) {
            RiskAssessment risk = t.risk() == null
                    ? new RiskAssessment("approve", null, "rules_fallback", null, List.of())
                    : new RiskAssessment(t.risk().decision(), t.risk().score(), t.risk().source(),
                            t.risk().modelVersion(),
                            t.risk().reasons().stream().map(r -> new RiskReason(r.code(), r.detail())).toList());
            return new TransferResponse(t.id(), t.sourceAccountId(), t.destinationAccountId(), t.amount(),
                    t.currency(), t.status(), t.description(), risk, t.holdExpiresAt(), t.metadata(),
                    t.createdAt(), t.updatedAt());
        }
    }

    /** RFC 9457 problem details, plus our stable machine-readable {@code code}. */
    public record TransferListResponse(List<TransferResponse> data, boolean hasMore) {
    }

    public record Problem(String type, String title, int status, String code, String detail) {
    }
}
