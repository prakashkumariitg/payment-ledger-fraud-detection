package dev.prakash.ledger.posting;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.audit.InvariantChecker;
import dev.prakash.ledger.common.LedgerException;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Many transfers at the same moment must never overdraw an account or deadlock. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ConcurrencyTest {

    @Autowired AccountService accountService;
    @Autowired PostingService postingService;
    @Autowired JournalEntryRepository entries;
    @Autowired InvariantChecker invariants;

    /** Runs all tasks on separate threads, released at the same instant by a latch. */
    private static <T> List<Future<T>> runAtOnce(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (Callable<T> task : tasks) {
            futures.add(pool.submit(() -> {
                start.await();
                return task.call();
            }));
        }
        start.countDown();   // go!
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        return futures;
    }

    @Test
    void fiftyParallelTransfersNeverOverdrawTheAccount() throws Exception {
        Account funding = accountService.create("External funding", "INR", AccountType.SYSTEM);
        Account asha = accountService.create("Asha Verma", "INR", AccountType.USER);
        postingService.post(new PostTransferCommand(funding.id(), asha.id(), 100_000, "INR", "₹1,000 deposit"));

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger insufficient = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            Account payee = accountService.create("Payee " + i, "INR", AccountType.USER);
            tasks.add(() -> {
                try {
                    postingService.post(new PostTransferCommand(asha.id(), payee.id(), 10_000, "INR", "₹100"));
                    succeeded.incrementAndGet();
                } catch (LedgerException e) {
                    if ("insufficient_funds".equals(e.code())) {
                        insufficient.incrementAndGet();
                    } else {
                        throw e;
                    }
                }
                return null;
            });
        }
        for (Future<Void> f : runAtOnce(tasks)) {
            f.get();   // re-throws any unexpected error (e.g. a deadlock)
        }

        System.out.printf("%n>>> 50 parallel ₹100 transfers from ₹1,000: %d succeeded, %d insufficient_funds, "
                + "final balance %d paise%n%n", succeeded.get(), insufficient.get(), entries.balanceOf(asha.id()));

        assertThat(entries.balanceOf(asha.id())).isGreaterThanOrEqualTo(0);
        assertThat(succeeded.get()).isEqualTo(10);
        assertThat(insufficient.get()).isEqualTo(40);
        assertThat(entries.balanceOf(asha.id())).isZero();
        assertThat(invariants.findViolations()).isEmpty();
    }

    @Test
    void hundredOppositeTransfersAtOnceDoNotDeadlock() throws Exception {
        Account funding = accountService.create("External funding", "INR", AccountType.SYSTEM);
        Account asha = accountService.create("Asha Verma", "INR", AccountType.USER);
        Account ravi = accountService.create("Ravi Kumar", "INR", AccountType.USER);
        postingService.post(new PostTransferCommand(funding.id(), asha.id(), 1_000_000, "INR", null));
        postingService.post(new PostTransferCommand(funding.id(), ravi.id(), 1_000_000, "INR", null));

        // 50 transfers Asha -> Ravi and 50 Ravi -> Asha, all released at the same moment.
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            boolean ashaPays = i % 2 == 0;
            Account from = ashaPays ? asha : ravi;
            Account to = ashaPays ? ravi : asha;
            tasks.add(() -> postingService.post(new PostTransferCommand(from.id(), to.id(), 1_000, "INR", null))
                    .transfer().status());
        }
        int posted = 0;
        for (Future<String> f : runAtOnce(tasks)) {
            if ("posted".equals(f.get())) {   // f.get() re-throws if Postgres killed a transaction for deadlock
                posted++;
            }
        }

        System.out.printf("%n>>> 100 opposite transfers at once: %d posted, 0 deadlocks%n%n", posted);
        assertThat(posted).isEqualTo(100);
        assertThat(entries.balanceOf(asha.id())).isEqualTo(1_000_000);   // 50 in, 50 out of ₹10 each
        assertThat(entries.balanceOf(ravi.id())).isEqualTo(1_000_000);
        assertThat(invariants.findViolations()).isEmpty();
    }
}
