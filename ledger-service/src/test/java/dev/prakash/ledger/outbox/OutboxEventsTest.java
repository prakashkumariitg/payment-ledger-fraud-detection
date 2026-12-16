package dev.prakash.ledger.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import dev.prakash.ledger.ScriptedRiskDecider;
import dev.prakash.ledger.TestcontainersConfiguration;
import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountService;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;
import dev.prakash.ledger.risk.RiskDecision;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every change of a transfer's state writes exactly one outbox event, in the same transaction (no Kafka needed here:
 * the relay is off). A change that rolls back leaves no event.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OutboxEventsTest {

    static final RiskDecision HOLD = new RiskDecision("hold", 0.8, "model", "lgbm-test", List.of());
    static final RiskDecision BLOCK = new RiskDecision("block", 0.97, "model", "lgbm-test", List.of());

    @Autowired AccountService accounts;
    @Autowired PostingService posting;
    @Autowired ScriptedRiskDecider risk;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    Account asha;
    Account ravi;

    @BeforeEach
    void setUp() {
        asha = accounts.create("Asha Verma", "INR", AccountType.USER);
        ravi = accounts.create("Ravi Kumar", "INR", AccountType.USER);
        posting.post(new PostTransferCommand(Account.EXTERNAL_FUNDING_ID, asha.id(), 100_000, "INR", "funding"));
    }

    @AfterEach
    void tearDown() {
        risk.reset();
    }

    @Test
    void approvedTransferWritesOnePostedEventDescribingTheCommittedRow() {
        String id = send(10_000).transfer().id();

        assertThat(types(id)).containsExactly("transfer.posted");
        Map<String, Object> data = jdbc.sql("SELECT payload->>'source_account_id' AS src, payload->>'amount' AS amt, "
                + "payload->>'status' AS st FROM outbox WHERE aggregate_id = :id").param("id", id).query().singleRow();
        assertThat(data).containsEntry("src", asha.id()).containsEntry("amt", "10000").containsEntry("st", "posted");
    }

    @Test
    void holdThenPostWritesHeldThenPostedInThatOrder() {
        risk.willReturn(HOLD);
        String id = send(5_000).transfer().id();
        posting.postHeld(id);

        assertThat(types(id)).containsExactly("transfer.held", "transfer.posted");
    }

    @Test
    void voidedBlockedExpiredAndReversedEachWriteTheirEvent() {
        risk.willReturn(HOLD);
        String voided = send(1_000).transfer().id();
        String expired = send(1_000).transfer().id();
        posting.voidHeld(voided);
        jdbc.sql("UPDATE transfers SET hold_expires_at = now() - interval '1 second' WHERE id = :id")
                .param("id", expired).update();
        assertThat(posting.expireDueHolds()).isGreaterThanOrEqualTo(1);   // the bulk statement writes events too

        risk.willReturn(BLOCK);
        String blocked = send(1_000).transfer().id();

        risk.reset();
        String original = send(2_000).transfer().id();
        String reversal = posting.reverse(original, "test").transfer().id();

        assertThat(types(voided)).containsExactly("transfer.held", "transfer.voided");
        assertThat(types(expired)).containsExactly("transfer.held", "transfer.expired");
        assertThat(types(blocked)).containsExactly("transfer.blocked");
        assertThat(types(reversal)).containsExactly("transfer.posted");
        assertThat(jdbc.sql("SELECT payload->>'reverses_transfer_id' FROM outbox WHERE aggregate_id = :id")
                .param("id", reversal).query(String.class).single()).isEqualTo(original);
    }

    @Test
    void whenTheTransactionRollsBackAfterTheEventWasWrittenTheEventIsGoneToo() {
        long before = jdbc.sql("SELECT COUNT(*) FROM outbox").query(Long.class).single();
        String[] id = new String[1];

        // The transfer and its event are written, then something later in the SAME transaction fails.
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            id[0] = send(1_000).transfer().id();          // PostingService joins this transaction
            assertThat(types(id[0])).containsExactly("transfer.posted");   // visible inside the transaction
            throw new IllegalStateException("fails after the event was written");
        })).hasMessageContaining("fails after");

        assertThat(jdbc.sql("SELECT COUNT(*) FROM transfers WHERE id = :id").param("id", id[0])
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM outbox").query(Long.class).single()).isEqualTo(before);
    }

    @Test
    void everyTransferHasEventsAndTheLatestOneMatchesItsCurrentStatus() {
        risk.willReturn(HOLD);
        posting.postHeld(send(700).transfer().id());
        risk.reset();
        send(300);

        List<String> mismatches = jdbc.sql("""
                SELECT t.id FROM transfers t
                LEFT JOIN LATERAL (SELECT type FROM outbox o WHERE o.aggregate_id = t.id ORDER BY o.id DESC LIMIT 1) e
                  ON true
                 WHERE (t.source_account_id = :a OR t.destination_account_id = :a)
                   AND e.type IS DISTINCT FROM 'transfer.' || t.status
                """).param("a", asha.id()).query(String.class).list();
        assertThat(mismatches).isEmpty();
    }

    private dev.prakash.ledger.posting.PostedTransfer send(long paise) {
        return posting.post(new PostTransferCommand(asha.id(), ravi.id(), paise, "INR", "test"));
    }

    private List<String> types(String transferId) {
        return jdbc.sql("SELECT type FROM outbox WHERE aggregate_id = :id ORDER BY id")
                .param("id", transferId).query(String.class).list();
    }
}
