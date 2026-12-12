package dev.prakash.ledger.posting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import dev.prakash.ledger.ScriptedRiskDecider;
import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.audit.InvariantChecker;
import dev.prakash.ledger.common.LedgerException;
import dev.prakash.ledger.risk.RiskDecision;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class HoldsTest {

    static final RiskDecision HOLD = new RiskDecision("hold", 0.83, "model", "lgbm-test",
            List.of(new RiskDecision.Reason("velocity_5m_high", "6 transfers in the last 5 minutes.")));
    static final RiskDecision BLOCK = new RiskDecision("block", 0.97, "model", "lgbm-test",
            List.of(new RiskDecision.Reason("amount_far_above_usual", "30 times the usual amount.")));

    @Autowired AccountService accountService;
    @Autowired PostingService posting;
    @Autowired JournalEntryRepository entries;
    @Autowired InvariantChecker invariants;
    @Autowired ScriptedRiskDecider risk;
    @Autowired JdbcClient jdbc;

    Account asha;
    Account ravi;

    @BeforeEach
    void setUp() {
        asha = accountService.create("Asha Verma", "INR", AccountType.USER);
        ravi = accountService.create("Ravi Kumar", "INR", AccountType.USER);
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha.id(), 100_000, "INR", "₹1,000"));
    }

    @AfterEach
    void tearDown() {
        risk.reset();
        assertThat(invariants.findViolations()).isEmpty();      // every test must leave the books consistent
    }

    private Transfer hold(long amount) {
        risk.willReturn(HOLD);
        Transfer t = posting.post(new PostTransferCommand(asha.id(), ravi.id(), amount, "INR", "held")).transfer();
        risk.reset();
        return t;
    }

    private String code(Throwable e) {
        return ((LedgerException) e).code();
    }

    @Test
    void holdReservesFundsWithoutWritingEntries() {
        Transfer t = hold(30_000);

        assertThat(t.status()).isEqualTo("held");
        assertThat(t.holdExpiresAt()).isNotNull();
        assertThat(t.risk().decision()).isEqualTo("hold");
        assertThat(t.risk().reasons()).extracting(RiskDecision.Reason::code).containsExactly("velocity_5m_high");
        assertThat(entries.findByTransferId(t.id())).isEmpty();             // no money moved
        Balance b = posting.balance(asha.id());
        assertThat(b.posted()).isEqualTo(100_000);
        assertThat(b.pendingDebits()).isEqualTo(30_000);
        assertThat(b.available()).isEqualTo(70_000);
    }

    @Test
    void spendingIsLimitedToAvailableNotPosted() {
        hold(30_000);

        assertThatThrownBy(() -> posting.post(new PostTransferCommand(asha.id(), ravi.id(), 80_000, "INR", null)))
                .extracting(this::code).isEqualTo("insufficient_funds");
        assertThat(posting.post(new PostTransferCommand(asha.id(), ravi.id(), 70_000, "INR", null))
                .transfer().status()).isEqualTo("posted");
        assertThat(posting.balance(asha.id()).available()).isZero();
    }

    @Test
    void postingAHoldMovesTheMoney() {
        Transfer t = hold(30_000);

        PostedTransfer posted = posting.postHeld(t.id());

        assertThat(posted.transfer().status()).isEqualTo("posted");
        assertThat(posted.entries()).hasSize(2);
        assertThat(posting.balance(asha.id())).isEqualTo(new Balance(70_000, 0));
        assertThat(posting.balance(ravi.id())).isEqualTo(new Balance(30_000, 0));
    }

    @Test
    void voidingAHoldReleasesTheReservation() {
        Transfer t = hold(30_000);

        assertThat(posting.voidHeld(t.id()).transfer().status()).isEqualTo("voided");

        assertThat(entries.findByTransferId(t.id())).isEmpty();
        assertThat(posting.balance(asha.id())).isEqualTo(new Balance(100_000, 0));
        assertThat(posting.balance(ravi.id())).isEqualTo(new Balance(0, 0));
    }

    @Test
    void resolvedTransfersCannotBeResolvedAgain() {
        Transfer t = hold(30_000);
        posting.postHeld(t.id());

        assertThatThrownBy(() -> posting.voidHeld(t.id())).extracting(this::code).isEqualTo("transfer_not_held");
        assertThatThrownBy(() -> posting.postHeld(t.id())).extracting(this::code).isEqualTo("transfer_not_held");
    }

    @Test
    void expiredHoldStopsReservingAndCannotBePostedEvenBeforeTheJobRuns() {
        Transfer t = hold(30_000);
        jdbc.sql("UPDATE transfers SET hold_expires_at = now() - interval '1 second' WHERE id = :id")
                .param("id", t.id()).update();

        // Lazy expiry: the job hasn't run (status is still 'held'), but the hold no longer counts or works.
        assertThat(posting.get(t.id()).status()).isEqualTo("held");
        assertThat(posting.balance(asha.id())).isEqualTo(new Balance(100_000, 0));
        assertThatThrownBy(() -> posting.postHeld(t.id())).extracting(this::code).isEqualTo("transfer_not_held");
        assertThatThrownBy(() -> posting.voidHeld(t.id())).extracting(this::code).isEqualTo("transfer_not_held");

        assertThat(posting.expireDueHolds()).isGreaterThanOrEqualTo(1);       // the job only tidies the status
        assertThat(posting.get(t.id()).status()).isEqualTo("expired");
        assertThat(entries.findByTransferId(t.id())).isEmpty();
    }

    @Test
    void postAndVoidRacingOnTheSameHoldHaveExactlyOneWinner() throws Exception {
        int postWins = 0;
        int voidWins = 0;
        for (int round = 0; round < 20; round++) {
            Transfer t = hold(1_000);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<String> post = pool.submit(() -> attempt(start, () -> posting.postHeld(t.id())));
            Future<String> voids = pool.submit(() -> attempt(start, () -> posting.voidHeld(t.id())));
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

            List<String> outcomes = List.of(post.get(), voids.get());
            assertThat(outcomes).containsOnlyOnce("won").contains("transfer_not_held");
            String finalStatus = posting.get(t.id()).status();
            if ("won".equals(post.get())) {
                postWins++;
                assertThat(finalStatus).isEqualTo("posted");
                assertThat(entries.findByTransferId(t.id())).hasSize(2);
            } else {
                voidWins++;
                assertThat(finalStatus).isEqualTo("voided");
                assertThat(entries.findByTransferId(t.id())).isEmpty();
            }
        }
        System.out.printf("%n>>> 20 post-vs-void races: post won %d, void won %d, double wins 0%n%n",
                postWins, voidWins);
    }

    private static String attempt(CountDownLatch start, Runnable action) throws InterruptedException {
        start.await();
        try {
            action.run();
            return "won";
        } catch (LedgerException e) {
            return e.code();
        }
    }

    @Test
    void blockedTransferIsRecordedButMovesNothing() {
        Account broke = accountService.create("No Money", "INR", AccountType.USER);
        risk.willReturn(BLOCK);

        Transfer t = posting.post(new PostTransferCommand(broke.id(), ravi.id(), 1_500_000, "INR", "crypto"))
                .transfer();

        assertThat(t.status()).isEqualTo("blocked");
        assertThat(t.risk().score()).isEqualTo(0.97);
        assertThat(entries.findByTransferId(t.id())).isEmpty();
        assertThat(posting.balance(broke.id())).isEqualTo(new Balance(0, 0));
    }

    @Test
    void reversalUndoesAPostedTransferWithNewLinkedEntries() {
        PostedTransfer original = posting.post(new PostTransferCommand(asha.id(), ravi.id(), 12_550, "INR", "rent"));

        PostedTransfer reversal = posting.reverse(original.transfer().id(), "dispute won");

        assertThat(reversal.transfer().sourceAccountId()).isEqualTo(ravi.id());
        assertThat(reversal.transfer().destinationAccountId()).isEqualTo(asha.id());
        assertThat(reversal.transfer().reversesTransferId()).isEqualTo(original.transfer().id());
        assertThat(reversal.entries()).extracting(JournalEntry::reversesEntryId)
                .containsExactlyInAnyOrderElementsOf(original.entries().stream().map(JournalEntry::id).toList());
        // The original is untouched; the net effect is zero.
        assertThat(posting.get(original.transfer().id()).status()).isEqualTo("posted");
        assertThat(entries.findByTransferId(original.transfer().id())).isEqualTo(original.entries());
        assertThat(posting.balance(asha.id()).posted()).isEqualTo(100_000);
        assertThat(posting.balance(ravi.id()).posted()).isZero();

        assertThatThrownBy(() -> posting.reverse(original.transfer().id(), "again"))
                .extracting(this::code).isEqualTo("already_reversed");
        assertThatThrownBy(() -> posting.reverse(reversal.transfer().id(), "undo the undo"))
                .extracting(this::code).isEqualTo("transfer_not_reversible");
    }

    @Test
    void heldTransfersCannotBeReversedAndReversalNeedsFunds() {
        Transfer held = hold(5_000);
        assertThatThrownBy(() -> posting.reverse(held.id(), "x"))
                .extracting(this::code).isEqualTo("transfer_not_reversible");

        PostedTransfer paid = posting.post(new PostTransferCommand(asha.id(), ravi.id(), 20_000, "INR", null));
        Account shop = accountService.create("Shop", "INR", AccountType.USER);
        posting.post(new PostTransferCommand(ravi.id(), shop.id(), 15_000, "INR", "Ravi spends it"));

        assertThatThrownBy(() -> posting.reverse(paid.transfer().id(), "too late"))
                .extracting(this::code).isEqualTo("insufficient_funds");
    }
}
