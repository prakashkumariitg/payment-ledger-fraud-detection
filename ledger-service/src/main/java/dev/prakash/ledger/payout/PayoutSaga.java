package dev.prakash.ledger.payout;

import java.time.Duration;
import java.util.function.Function;

import dev.prakash.ledger.account.Account;
import dev.prakash.ledger.account.AccountRepository;
import dev.prakash.ledger.account.AccountType;
import dev.prakash.ledger.common.Ids;
import dev.prakash.ledger.common.LedgerException;
import dev.prakash.ledger.payout.Payout.State;
import dev.prakash.ledger.posting.PostTransferCommand;
import dev.prakash.ledger.posting.PostingService;
import dev.prakash.ledger.posting.Transfer;
import dev.prakash.ledger.risk.RiskDecision;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pays money out to an outside bank: an orchestrated saga (ADR 0012).
 *
 * <pre>
 *  RESERVING ──────► CHARGING_FEE ──► SENDING ══ bank paid ══► SETTLING ──► COMPLETED
 *  user→clearing     user→fees        ask the bank             clearing→outside world
 *    │   ▲ posted        │                │ bank refused
 *    ▼   │               │                ▼
 *  AWAITING_REVIEW       │            REFUNDING_FEE (reverse the fee)
 *    │ voided/expired    ▼                │
 *    ▼               REFUNDING ◄──────────┘ (reverse the reserve)
 *  FAILED ◄──────────────┘
 * </pre>
 *
 * <p>The bank paying is the point of no return. Before it, a definite "no" compensates the finished steps in reverse
 * order. After it, the only way is forward. When the bank's answer is unknown, neither: ask again, same reference.
 *
 * <p>Every step: lock the payout, check it is still at this step, move the money, save the next state, COMMIT once.
 * So a step and its record can't be separated by a crash, and a second worker finds the state already changed.
 * The fraud check and the bank are called outside any transaction, so no lock ever waits for the network.
 */
@Service
public class PayoutSaga {

    /** Longer than one step can take (bank timeout 2 s); a payout left by a dead worker is picked up after this. */
    static final Duration LEASE = Duration.ofSeconds(10);
    /** Holds normally end by an event (PayoutEvents); this slow check covers the case where events aren't flowing. */
    static final Duration REVIEW_CHECK = Duration.ofSeconds(60);
    private static final int WARN_AFTER = 8;
    private static final Logger log = LoggerFactory.getLogger(PayoutSaga.class);

    private final PayoutRepository payouts;
    private final PostingService posting;
    private final AccountRepository accounts;
    private final BankClient bank;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;
    private final long fee;
    private final Duration retryBase;

    public PayoutSaga(PayoutRepository payouts, PostingService posting, AccountRepository accounts, BankClient bank,
            TransactionTemplate tx, MeterRegistry meters, @Value("${ledger.payouts.fee}") long fee,
            @Value("${ledger.payouts.retry-base}") Duration retryBase) {
        this.payouts = payouts;
        this.posting = posting;
        this.accounts = accounts;
        this.bank = bank;
        this.tx = tx;
        this.meters = meters;
        this.fee = fee;
        this.retryBase = retryBase;
    }

    /** Only records the request; a worker runs the steps. Joins the caller's transaction (the idempotency record). */
    public Payout create(String sourceAccountId, long amount, String currency, String bankAccount) {
        if (amount <= 0) {
            throw LedgerException.validation("amount must be greater than 0 (in paise)");
        }
        if (!"INR".equals(currency)) {
            throw LedgerException.validation("currency must be INR in v0.1");
        }
        Account source = accounts.findById(sourceAccountId)
                .orElseThrow(() -> LedgerException.notFound("account", sourceAccountId));
        if (source.type() != AccountType.USER) {
            throw LedgerException.validation("payouts are made from user accounts only");
        }
        String id = Ids.newPayoutId();
        payouts.insert(id, sourceAccountId, bankAccount, amount, fee, Ids.newTransferId());
        return payouts.find(id).orElseThrow();
    }

    /** Claims and runs one due payout; false if none was due. */
    public boolean runOneDue() {
        return payouts.claimDue(LEASE).map(id -> {
            run(id);
            return true;
        }).orElse(false);
    }

    /** Runs steps until the payout finishes, has to wait, or a step fails for a technical reason (retried later). */
    void run(String id) {
        try {
            while (step(payouts.find(id).orElseThrow())) {
                // each step committed its own transaction
            }
        } catch (RuntimeException e) {
            int failed = payouts.retryIn(id, backoff(payouts.find(id).orElseThrow().attempts()));
            State state = payouts.find(id).orElseThrow().state();
            if (failed >= WARN_AFTER) {
                log.warn("payout {} is stuck at {} after {} tries, a person should look: {}", id, state, failed, e.toString());
            } else {
                log.info("payout {}: {} failed (try {}), will retry: {}", id, state, failed, e.toString());
            }
        }
    }

    /** Runs the step that {@code p} is at. Returns false when there is nothing more to do now. */
    boolean step(Payout p) {
        return switch (p.state()) {
            case RESERVING -> reserve(p);
            case AWAITING_REVIEW -> checkReview(p);
            case CHARGING_FEE -> orCompensate(p, State.REFUNDING, locked -> {
                payouts.recordStep(p.id(), "fee", posting.postInternal(p.sourceAccountId(), Account.PAYOUT_FEES_ID,
                        p.fee(), "Fee for payout " + p.id()).transfer().id());
                return State.SENDING;
            });
            case SENDING -> send(p);
            case SETTLING -> inStep(p, null, locked -> {
                payouts.recordStep(p.id(), "settle", posting.postInternal(Account.PAYOUT_CLEARING_ID,
                        Account.EXTERNAL_FUNDING_ID, p.amount(), "Payout " + p.id() + " settled").transfer().id());
                return State.COMPLETED;
            });
            case REFUNDING_FEE -> inStep(p, null, locked -> refund(p, "fee", State.REFUNDING));
            case REFUNDING -> inStep(p, null, locked -> refund(p, "reserve", State.FAILED));
            case COMPLETED, FAILED -> false;
        };
    }

    private boolean reserve(Payout p) {
        PostTransferCommand cmd = new PostTransferCommand(p.sourceAccountId(), Account.PAYOUT_CLEARING_ID, p.amount(),
                p.currency(), "Payout " + p.id());
        RiskDecision decision = posting.assess(p.reserveTransferId(), cmd);      // network call: before any lock
        return orCompensate(p, State.FAILED, locked -> {                         // nothing done yet: nothing to undo
            Transfer t = posting.postAssessed(p.reserveTransferId(), cmd, decision).transfer();
            payouts.recordStep(p.id(), "reserve", t.id());
            return afterReserve(t);
        });
    }

    private boolean checkReview(Payout p) {
        return inStep(p, null, locked -> afterReserve(posting.get(p.reserveTransferId())));
    }

    private static State afterReserve(Transfer t) {
        return switch (t.status()) {
            case "posted" -> State.CHARGING_FEE;
            case "held" -> State.AWAITING_REVIEW;
            default -> throw new Refused(State.FAILED, "reserve_" + t.status());  // blocked, voided, expired
        };
    }

    private boolean send(Payout p) {
        BankClient.Answer answer;
        try {
            answer = bank.pay(p.id(), p.bankAccount(), p.amount(), p.currency());
        } catch (BankClient.BankOutcomeUnknown e) {
            meters.counter("ledger.payouts.bank", "answer", "unknown").increment();
            throw e;                                     // stay in SENDING and ask again: never guess, never refund
        }
        meters.counter("ledger.payouts.bank", "answer", answer.paid() ? "paid" : "refused").increment();
        return inStep(p, answer.paid() ? null : "bank_refused_" + answer.refusalReason(),
                locked -> answer.paid() ? State.SETTLING : State.REFUNDING_FEE);
    }

    /** Compensation = a new, opposite transfer linked to the original. The history keeps both. */
    private State refund(Payout p, String step, State next) {
        String original = payouts.steps(p.id()).get(step);
        String reversal = posting.reverse(original, "payout " + p.id() + " failed").transfer().id();
        payouts.recordStep(p.id(), "fee".equals(step) ? "refund_fee" : "refund", reversal);
        return next;
    }

    /** One step, one transaction. The work returns the next state; the state and the money commit together. */
    private boolean inStep(Payout p, String failureCode, Function<Payout, State> work) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            Payout locked = payouts.lock(p.id());
            if (locked.state() != p.state()) {
                return true;                              // another worker did this step: look at the new state
            }
            State next;
            String failure = failureCode;
            try {
                next = work.apply(locked);
            } catch (Refused e) {                         // a definite "no" that moved nothing in this transaction
                next = e.next;
                failure = e.code;
            }
            if (next == State.AWAITING_REVIEW && locked.state() == State.AWAITING_REVIEW) {
                payouts.checkAgainIn(p.id(), REVIEW_CHECK);
                return false;
            }
            payouts.advance(p.id(), next, failure, next == State.AWAITING_REVIEW ? REVIEW_CHECK : LEASE);
            if (next.finished()) {
                meters.counter("ledger.payouts.finished", "state", next.db()).increment();
            }
            return !next.finished() && next != State.AWAITING_REVIEW;
        }));
    }

    /**
     * Like {@link #inStep}, but a business "no" from the ledger (insufficient funds, frozen account) starts the
     * compensation. The failed transaction has rolled back, so the new state is saved in its own; a crash between
     * the two only means the step is tried again.
     */
    private boolean orCompensate(Payout p, State compensateFrom, Function<Payout, State> work) {
        try {
            return inStep(p, null, work);
        } catch (LedgerException e) {
            return inStep(p, e.code(), locked -> compensateFrom);
        }
    }

    private Duration backoff(int attempts) {
        long ms = retryBase.toMillis() << Math.min(attempts, 8);       // base, 2x, 4x, ... up to 256x
        return Duration.ofMillis(ms);
    }

    /** The reserve transfer ended in a state that can't continue. No money moved, so nothing needs undoing. */
    private static final class Refused extends RuntimeException {
        private final State next;
        private final String code;

        Refused(State next, String code) {
            super(code, null, false, false);
            this.next = next;
            this.code = code;
        }
    }
}
