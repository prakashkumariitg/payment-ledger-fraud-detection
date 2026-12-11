package dev.prakash.ledger.posting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.common.Ids;
import dev.prakash.ledger.common.LedgerException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;



@SpringBootTest
@Import(dev.prakash.ledger.TestcontainersConfiguration.class)
class PostingServiceTest {

    @Autowired AccountService accountService;
    @Autowired PostingService postingService;
    @Autowired JournalEntryRepository entries;
    @Autowired TransferRepository transfers;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    Account funding;
    Account asha;
    Account ravi;

    @BeforeEach
    void setUp() {
        // Fresh accounts per test, so tests never depend on each other's data.
        funding = accountService.create("External funding", "INR", AccountType.SYSTEM);
        asha = accountService.create("Asha Verma", "INR", AccountType.USER);
        ravi = accountService.create("Ravi Kumar", "INR", AccountType.USER);
        // Money enters the ledger from a system account: ₹5,000.00 to Asha.
        postingService.post(new PostTransferCommand(funding.id(), asha.id(), 500_000, "INR", "Initial deposit"));
    }

    @Test
    void transferWritesOneDebitAndOneCreditThatSumToZero() {
        PostedTransfer result = postingService.post(
                new PostTransferCommand(asha.id(), ravi.id(), 12_550, "INR", "Rent share"));

        assertThat(result.transfer().status()).isEqualTo("posted");
        assertThat(result.transfer().id()).startsWith("trf_");

        List<JournalEntry> written = result.entries();
        assertThat(written).hasSize(2);
        assertThat(written).anySatisfy(e -> {
            assertThat(e.accountId()).isEqualTo(asha.id());
            assertThat(e.direction()).isEqualTo(Direction.DEBIT);
            assertThat(e.amount()).isEqualTo(12_550);
        });
        assertThat(written).anySatisfy(e -> {
            assertThat(e.accountId()).isEqualTo(ravi.id());
            assertThat(e.direction()).isEqualTo(Direction.CREDIT);
            assertThat(e.amount()).isEqualTo(12_550);
        });
        assertThat(written.stream().mapToLong(JournalEntry::signedAmount).sum()).isZero();
    }

    @Test
    void balancesAreDerivedFromEntries() {
        postingService.post(new PostTransferCommand(asha.id(), ravi.id(), 12_550, "INR", "Rent share"));

        assertThat(entries.balanceOf(asha.id())).isEqualTo(500_000 - 12_550);   // ₹4,874.50
        assertThat(entries.balanceOf(ravi.id())).isEqualTo(12_550);             // ₹125.50
        assertThat(entries.balanceOf(funding.id())).isEqualTo(-500_000);        // system account may be negative
    }

    @Test
    void allEntriesInTheLedgerSumToZero() {
        postingService.post(new PostTransferCommand(asha.id(), ravi.id(), 12_550, "INR", null));
        postingService.post(new PostTransferCommand(ravi.id(), asha.id(), 2_000, "INR", null));

        assertThat(entries.netOfAllEntries()).isZero();
    }

    @Test
    void rejectsInvalidTransfersBeforeWritingAnything() {
        assertThatThrownBy(() -> postingService.post(new PostTransferCommand(asha.id(), asha.id(), 100, "INR", null)))
                .isInstanceOf(LedgerException.class)
                .extracting(e -> ((LedgerException) e).code()).isEqualTo("same_account");

        assertThatThrownBy(() -> postingService.post(new PostTransferCommand(asha.id(), ravi.id(), 0, "INR", null)))
                .extracting(e -> ((LedgerException) e).code()).isEqualTo("validation_error");

        String missing = Ids.newAccountId();
        assertThatThrownBy(() -> postingService.post(new PostTransferCommand(asha.id(), missing, 100, "INR", null)))
                .extracting(e -> ((LedgerException) e).code()).isEqualTo("not_found");

        assertThat(entries.balanceOf(asha.id())).isEqualTo(500_000);   // nothing moved
    }

    @Test
    void databaseRejectsAnUnbalancedTransferAndRollsBackEverything() {
        String transferId = Ids.newTransferId();

        // Bypass the service and write a broken posting directly: debit 12550 but credit only 12000.
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            transfers.insert(new Transfer(transferId, asha.id(), ravi.id(), 12_550, "INR", "posted", null, null));
            entries.insert(new JournalEntry(Ids.newEntryId(), transferId, asha.id(), Direction.DEBIT,
                    12_550, "INR", null, null));
            entries.insert(new JournalEntry(Ids.newEntryId(), transferId, ravi.id(), Direction.CREDIT,
                    12_000, "INR", null, null));
        })).rootCause().hasMessageContaining("unbalanced transfer " + transferId);

        // The deferred check failed at COMMIT, so the whole transaction rolled back: not even the transfer row exists.
        assertThat(transfers.findById(transferId)).isEmpty();
        assertThat(entries.findByTransferId(transferId)).isEmpty();
        assertThat(entries.balanceOf(asha.id())).isEqualTo(500_000);
    }

    @Test
    void databaseForbidsEditingOrDeletingEntries() {
        PostedTransfer result = postingService.post(new PostTransferCommand(asha.id(), ravi.id(), 12_550, "INR", null));
        String entryId = result.entries().getFirst().id();

        assertThatThrownBy(() -> jdbc.sql("UPDATE journal_entries SET amount = 1 WHERE id = :id")
                .param("id", entryId).update())
                .rootCause().hasMessageContaining("append-only");

        assertThatThrownBy(() -> jdbc.sql("DELETE FROM journal_entries WHERE id = :id")
                .param("id", entryId).update())
                .rootCause().hasMessageContaining("append-only");

        assertThat(entries.findByTransferId(result.transfer().id())).hasSize(2);
    }
}
