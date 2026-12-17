package dev.prakash.ledger.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.prakash.ledger.ScriptedRiskDecider;
import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.audit.InvariantChecker;
import dev.prakash.ledger.payout.FakeBank.Fault;
import dev.prakash.ledger.payout.Payout.State;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;
import dev.prakash.ledger.risk.RiskDecision;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Every step failed in turn, against a real Postgres and a bank over real HTTP. After each scenario: the payout is
 * finished, the books pass every invariant, clearing is back to zero and the bank paid exactly the completed ones.
 * Workers are off: the test runs the steps, so each scenario is deterministic.
 */
@SpringBootTest(properties = {"ledger.payouts.workers.enabled=false", "ledger.payouts.retry-base=PT0S",
        "ledger.bank.timeout=PT0.3S"})
@Import(TestcontainersConfiguration.class)
class PayoutSagaTest {

    static final long AMOUNT = 100_000;
    static final long FEE = 500;
    static final RiskDecision HOLD = new RiskDecision("hold", 0.8, "model", "lgbm-test", List.of());
    static final RiskDecision BLOCK = new RiskDecision("block", 0.97, "model", "lgbm-test", List.of());
    static final FakeBank BANK = new FakeBank();

    @DynamicPropertySource
    static void bank(DynamicPropertyRegistry r) {
        r.add("ledger.bank.url", BANK::url);
    }

    @Autowired PayoutSaga saga;
    @MockitoSpyBean PayoutRepository payouts;
    @Autowired PostingService posting;
    @Autowired AccountService accounts;
    @Autowired InvariantChecker audit;
    @Autowired ScriptedRiskDecider risk;
    @Autowired JdbcClient jdbc;

    String asha;
    long worldBefore;
    long feesBefore;

    @BeforeEach
    void setUp() {
        BANK.reset();
        asha = fundedUser(AMOUNT + FEE + 1_000);
        worldBefore = posting.balanceOf(Account.EXTERNAL_FUNDING_ID);
        feesBefore = posting.balanceOf(Account.PAYOUT_FEES_ID);
    }

    @AfterEach
    void theBooksAreRightAndNothingIsHalfDone() {
        risk.reset();
        assertThat(audit.findViolations()).isEmpty();
        assertThat(posting.balanceOf(Account.PAYOUT_CLEARING_ID)).as("clearing").isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM payouts WHERE next_attempt_at IS NOT NULL").query(Long.class).single())
                .as("unfinished payouts").isZero();
    }

    @Test
    void paysOutAndSettles() {
        Payout p = create();

        saga.run(p.id());

        assertCompleted(p);
        assertThat(BANK.requests).hasValue(1);
        assertThat(payouts.steps(p.id())).containsOnlyKeys("reserve", "fee", "settle");
    }

    @Test
    void aBankRefusalGivesBackTheMoneyAndTheFeeAsNewEntries() {
        BANK.script.add(Fault.REFUSE);
        Payout p = create();

        saga.run(p.id());

        assertFailed(p, "bank_refused_account_closed");
        // Not a rollback: the statement keeps funding, payout, fee and both refunds.
        assertThat(posting.list(asha, "posted", null, 10).data()).hasSize(5);
        assertThat(payouts.steps(p.id())).containsOnlyKeys("reserve", "fee", "refund_fee", "refund");
    }

    @Test
    void whenTheFeeCantBeChargedThePayoutIsUndoneAndTheBankNeverHearsOfIt() {
        asha = fundedUser(AMOUNT);                                 // enough for the payout, not for the fee
        Payout p = create();

        saga.run(p.id());

        assertFailed(p, "insufficient_funds");
        assertThat(posting.balanceOf(asha)).isEqualTo(AMOUNT);
        assertThat(payouts.steps(p.id())).containsOnlyKeys("reserve", "refund");
        assertThat(BANK.requests).hasValue(0);
    }

    @Test
    void withoutFundsNothingMoves() {
        asha = fundedUser(AMOUNT - 1);
        Payout p = create();

        saga.run(p.id());

        assertFailed(p, "insufficient_funds");
        assertThat(payouts.steps(p.id())).isEmpty();
    }

    @Test
    void aPayoutTheFraudCheckBlocksMovesNothing() {
        risk.willReturn(BLOCK);
        Payout p = create();

        saga.run(p.id());

        assertFailed(p, "reserve_blocked");
        assertThat(posting.get(p.reserveTransferId()).status()).isEqualTo("blocked");
    }

    @ParameterizedTest
    @CsvSource({"post,completed,", "void,failed,reserve_voided", "expire,failed,reserve_expired"})
    void aHeldPayoutWaitsForTheReviewThenContinuesOrEnds(String review, String end, String failure) {
        risk.willReturn(HOLD);
        Payout p = create();
        saga.run(p.id());
        assertThat(state(p)).isEqualTo(State.AWAITING_REVIEW);
        assertThat(BANK.requests).hasValue(0);
        assertThat(saga.runOneDue()).as("nothing to do while waiting").isFalse();

        switch (review) {
            case "post" -> posting.postHeld(p.reserveTransferId());
            case "void" -> posting.voidHeld(p.reserveTransferId());
            default -> {
                jdbc.sql("UPDATE transfers SET hold_expires_at = now() - interval '1 second' WHERE id = :id")
                        .param("id", p.reserveTransferId()).update();
                posting.expireDueHolds();
            }
        }
        assertThat(audit.findViolations()).as("approved but not yet woken").isEmpty();
        assertThat(payouts.wakeWaitingOn(p.reserveTransferId())).isEqualTo(1);
        assertThat(saga.runOneDue()).isTrue();

        if ("completed".equals(end)) {
            assertCompleted(p);
        } else {
            assertFailed(p, failure);
        }
        assertThat(payouts.wakeWaitingOn(p.reserveTransferId())).as("a duplicate event does nothing").isZero();
    }

    @Test
    void refundsReachAnAccountFrozenMeanwhile() {
        risk.willReturn(HOLD);
        Payout p = create();
        saga.run(p.id());
        posting.postHeld(p.reserveTransferId());
        jdbc.sql("UPDATE accounts SET status = 'frozen' WHERE id = :a").param("a", asha).update();

        saga.run(p.id());

        assertFailed(p, "account_not_active");
    }

    /** The hard case: the bank DID pay but we can't know it. Refunding now would pay Asha twice. */
    @ParameterizedTest
    @EnumSource(names = {"PAYS_BUT_ANSWERS_TOO_LATE", "PAYS_BUT_DROPS_THE_CONNECTION"})
    void anUnknownAnswerIsAskedAgainAndTheBankPaysOnce(Fault fault) {
        BANK.script.add(fault);
        Payout p = create();

        saga.run(p.id());
        assertWaitingForTheBank(p);

        saga.run(p.id());
        assertCompleted(p);
        assertThat(BANK.requests).hasValue(2);
        assertThat(BANK.moneySent).containsOnlyKeys(p.id()).containsEntry(p.id(), AMOUNT);
    }

    /** Not paid, but not a definite "no" either, even for a 4xx that says "refused". */
    @ParameterizedTest
    @EnumSource(names = {"ERROR_500", "ERROR_400", "GARBAGE", "SILENT"})
    void aBrokenBankIsNeverTakenAsARefusal(Fault fault) {
        BANK.script.addAll(List.of(fault, fault, fault));
        Payout p = create();

        for (int i = 1; i <= 3; i++) {
            saga.run(p.id());
            assertWaitingForTheBank(p);
            assertThat(payouts.find(p.id()).orElseThrow().attempts()).isEqualTo(i);
        }

        saga.run(p.id());
        assertCompleted(p);
    }

    @Test
    void aRefusalLearnedOnTheSecondTryCompensates() {
        BANK.script.add(Fault.REFUSES_BUT_ANSWERS_TOO_LATE);
        Payout p = create();

        saga.run(p.id());
        assertWaitingForTheBank(p);

        saga.run(p.id());
        assertFailed(p, "bank_refused_account_closed");
    }

    /**
     * Dies after a step's money moved but before its COMMIT, at every step of the way out and the way back. The
     * movement must disappear with the state change, and the repeat must do it exactly once.
     */
    @ParameterizedTest
    @CsvSource({"false,CHARGING_FEE", "false,SENDING", "false,SETTLING", "false,COMPLETED",
            "true,REFUNDING_FEE", "true,REFUNDING", "true,FAILED"})
    void aCrashJustBeforeAnyCommitLosesNothingAndRepeatsNothing(boolean bankRefuses, State saving) {
        if (bankRefuses) {
            BANK.script.add(Fault.REFUSE);
        }
        Payout p = create();
        doThrow(new IllegalStateException("crash")).doCallRealMethod()
                .when(payouts).advance(eq(p.id()), eq(saving), any(), any());

        saga.run(p.id());
        assertThat(state(p)).as("still at the step before").isNotEqualTo(saving);
        assertThat(audit.findViolations()).isEmpty();

        saga.run(p.id());
        if (bankRefuses) {
            assertFailed(p, "bank_refused_account_closed");
        } else {
            assertCompleted(p);
        }
    }

    @Test
    void settlementIsRetriedNeverRefunded() {
        Payout p = create();
        doThrow(new IllegalStateException("database trouble")).doThrow(new IllegalStateException("still"))
                .doCallRealMethod().when(payouts).recordStep(eq(p.id()), eq("settle"), anyString());

        saga.run(p.id());
        saga.run(p.id());
        assertThat(state(p)).isEqualTo(State.SETTLING);

        saga.run(p.id());
        assertCompleted(p);
    }

    /**
     * A slow worker (say its bank call outlived the lease) acts on the payout as it read it, after another worker has
     * finished it. Deterministic, unlike the race below: whatever state it saw, nothing may change.
     */
    @ParameterizedTest
    @CsvSource({"false,RESERVING", "false,CHARGING_FEE", "false,SENDING", "false,SETTLING",
            "true,SENDING", "true,REFUNDING_FEE", "true,REFUNDING"})
    void aWorkerWithAnOutdatedViewChangesNothing(boolean bankRefuses, State seen) {
        if (bankRefuses) {
            BANK.script.add(Fault.REFUSE);
        }
        Payout p = create();
        saga.run(p.id());
        Payout finished = payouts.find(p.id()).orElseThrow();

        assertThat(saga.step(new Payout(p.id(), p.sourceAccountId(), p.bankAccount(), p.amount(), p.fee(),
                p.currency(), seen, null, p.reserveTransferId(), 0, p.createdAt(), p.updatedAt()))).isTrue();

        assertThat(payouts.find(p.id())).contains(finished);
    }

    /** More workers than payouts, all pushing the same ones: the row lock and the state check let one win each step. */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)   // without the state check they never finish
    void manyWorkersOnTheSamePayoutsDoEachStepOnce() throws Exception {
        asha = fundedUser(20 * (AMOUNT + FEE));
        List<Payout> all = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            if (i % 4 == 3) {
                BANK.script.add(Fault.REFUSE);
            }
            all.add(create());
        }
        ExecutorService pool = Executors.newFixedThreadPool(8, Thread.ofPlatform().daemon().factory());
        try {
            List<Callable<Void>> work = new ArrayList<>();
            for (int w = 0; w < 8; w++) {
                work.add(() -> {
                    all.forEach(p -> saga.run(p.id()));
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(work)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        long completed = all.stream().filter(p -> state(p) == State.COMPLETED).count();
        assertThat(all).allMatch(p -> state(p).finished());
        assertThat(BANK.moneySent).hasSize((int) completed);
        assertThat(posting.balanceOf(asha)).isEqualTo((20 - completed) * (AMOUNT + FEE));
    }

    @Test
    void aPayoutLeftByADeadWorkerIsPickedUpWhenItsLeaseEnds() {
        Payout p = create();
        assertThat(payouts.claimDue(PayoutSaga.LEASE)).contains(p.id());       // the worker dies here
        assertThat(saga.runOneDue()).as("still leased").isFalse();

        jdbc.sql("UPDATE payouts SET next_attempt_at = next_attempt_at - interval '10 seconds' WHERE id = :id")
                .param("id", p.id()).update();
        assertThat(saga.runOneDue()).isTrue();
        assertCompleted(p);
    }

    /** The two payout checks must be able to fail, or a clean audit means nothing. */
    @Test
    void theAuditNoticesAHalfDonePayout() {
        BANK.script.add(Fault.ERROR_500);
        Payout p = create();
        saga.run(p.id());                                          // reserved and charged, bank not answered

        jdbc.sql("UPDATE payouts SET state = 'completed', next_attempt_at = NULL WHERE id = :id")
                .param("id", p.id()).update();
        assertThat(audit.findViolations()).singleElement().asString().contains("payout clearing holds 100000");
        jdbc.sql("UPDATE payouts SET state = 'failed', failure_code = 'x' WHERE id = :id").param("id", p.id()).update();
        assertThat(audit.findViolations()).hasSize(2).anyMatch(v -> v.contains("took 100500 from the customer"));

        jdbc.sql("UPDATE payouts SET state = 'sending', failure_code = NULL, next_attempt_at = now() WHERE id = :id")
                .param("id", p.id()).update();
        saga.run(p.id());
        assertCompleted(p);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private String fundedUser(long amount) {
        String id = accounts.create("Asha", "INR", AccountType.USER).id();
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, id, amount, "INR", "funding"));
        worldBefore = posting.balanceOf(Account.EXTERNAL_FUNDING_ID);
        return id;
    }

    private Payout create() {
        return saga.create(asha, AMOUNT, "INR", "HDFC-0042");
    }

    private State state(Payout p) {
        return payouts.find(p.id()).orElseThrow().state();
    }

    private void assertWaitingForTheBank(Payout p) {
        assertThat(state(p)).isEqualTo(State.SENDING);
        assertThat(posting.balanceOf(Account.PAYOUT_CLEARING_ID)).as("money stays in clearing").isEqualTo(AMOUNT);
        assertThat(audit.findViolations()).isEmpty();
    }

    private void assertCompleted(Payout p) {
        assertThat(state(p)).isEqualTo(State.COMPLETED);
        assertThat(posting.balanceOf(asha)).isEqualTo(1_000);
        assertThat(posting.balanceOf(Account.PAYOUT_FEES_ID) - feesBefore).isEqualTo(FEE);
        assertThat(posting.balanceOf(Account.EXTERNAL_FUNDING_ID) - worldBefore).isEqualTo(AMOUNT);
        assertThat(BANK.moneySent).containsEntry(p.id(), AMOUNT);
    }

    private void assertFailed(Payout p, String code) {
        Payout now = payouts.find(p.id()).orElseThrow();
        assertThat(now.state()).isEqualTo(State.FAILED);
        assertThat(now.failureCode()).isEqualTo(code);
        assertThat(posting.balanceOf(Account.PAYOUT_FEES_ID)).isEqualTo(feesBefore);
        assertThat(posting.balanceOf(Account.EXTERNAL_FUNDING_ID)).isEqualTo(worldBefore);
        assertThat(posting.balanceOf(asha)).as("every paisa came back").isEqualTo(fundingOf(asha));
        assertThat(BANK.moneySent).doesNotContainKey(p.id());
    }

    private long fundingOf(String account) {
        return posting.list(account, "posted", null, 100).data().stream()
                .filter(t -> t.sourceAccountId().equals(Account.EXTERNAL_FUNDING_ID)).mapToLong(t -> t.amount()).sum();
    }
}
