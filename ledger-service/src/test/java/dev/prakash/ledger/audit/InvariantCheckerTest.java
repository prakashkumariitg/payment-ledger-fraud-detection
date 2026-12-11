package dev.prakash.ledger.audit;

import static org.assertj.core.api.Assertions.assertThat;

import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.common.Ids;
import dev.prakash.ledger.posting.Direction;
import dev.prakash.ledger.posting.JournalEntry;
import dev.prakash.ledger.posting.JournalEntryRepository;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;
import dev.prakash.ledger.posting.Transfer;
import dev.prakash.ledger.posting.TransferRepository;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class InvariantCheckerTest {

    @Autowired InvariantChecker invariants;
    @Autowired AccountService accountService;
    @Autowired PostingService postingService;
    @Autowired TransferRepository transfers;
    @Autowired JournalEntryRepository entries;
    @Autowired TransactionTemplate tx;

    @Test
    void detectsANegativeUserBalanceWrittenBehindTheServicesBack() {
        Account broke = accountService.create("Broke User", "INR", AccountType.USER);
        Account other = accountService.create("Other User", "INR", AccountType.USER);

        // A buggy writer skips the funds check: balanced (so the DB trigger allows it), but overdraws a user.
        String transferId = Ids.newTransferId();
        tx.executeWithoutResult(status -> {
            transfers.insert(new Transfer(transferId, broke.id(), other.id(), 500, "INR", "posted", null, null));
            entries.insert(new JournalEntry(Ids.newEntryId(), transferId, broke.id(), Direction.DEBIT, 500, "INR",
                    null, null));
            entries.insert(new JournalEntry(Ids.newEntryId(), transferId, other.id(), Direction.CREDIT, 500, "INR",
                    null, null));
        });

        assertThat(invariants.findViolations())
                .anySatisfy(v -> assertThat(v).contains("user account " + broke.id() + " is negative: -500"));

        // Fix it the ledger way: new entries, never edits. Fund the account to bring it back to zero.
        postingService.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, broke.id(), 500, "INR",
                "Correction for " + transferId));
        assertThat(invariants.findViolations()).isEmpty();
    }
}
