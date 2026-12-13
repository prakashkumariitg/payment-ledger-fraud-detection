package dev.prakash.ledger.risk;

import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The fallback when the model can't answer: simple rules on the ledger's own data, so payments keep flowing with
 * some protection. Weaker than the model (on the test days: 45% precision vs 85%), far better than nothing.
 *
 * <p>Rules only ever HOLD, never block: they're imprecise, a wrongly blocked honest user is expensive, and a hold
 * lets a human correct the mistake. Reads run outside the posting transaction and its locks; a slightly stale count
 * is fine for a fraud rule (the funds check, which must be exact, stays under the lock).
 */
@Component
public class RulesRiskDecider {

    static final int VELOCITY_5M = 3;                     // transfers already sent in the last 5 minutes
    static final long LARGE_NEW_PAYEE = 20_000_00;        // ₹20,000 in paise, to someone never paid before
    static final long VERY_LARGE = 2_00_000_00;           // ₹2,00,000 to anyone

    private final JdbcClient jdbc;

    public RulesRiskDecider(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Deliberately not a {@link RiskDecider} bean: the ledger has exactly one of those (the resilient one). */
    public RiskDecision decide(RiskRequest r) {
        if (isInternal(r)) {                              // internal funding: not a customer payment
            return new RiskDecision("approve", null, "rules_fallback", null, List.of());
        }
        List<RiskDecision.Reason> reasons = new ArrayList<>();
        long recent = jdbc.sql("""
                SELECT count(*) FROM transfers
                WHERE source_account_id = :source AND created_at > now() - interval '5 minutes'
                """).param("source", r.sourceAccountId()).query(Long.class).single();
        if (recent >= VELOCITY_5M) {
            reasons.add(new RiskDecision.Reason("velocity_5m_high",
                    recent + " transfers from this account in the last 5 minutes."));
        }
        if (r.amount() >= LARGE_NEW_PAYEE && !paidBefore(r.sourceAccountId(), r.destinationAccountId())) {
            reasons.add(new RiskDecision.Reason("large_new_payee",
                    "First transfer to this recipient, and a large amount."));
        }
        if (r.amount() >= VERY_LARGE) {
            reasons.add(new RiskDecision.Reason("very_large_amount", "Amount above the review limit."));
        }
        return new RiskDecision(reasons.isEmpty() ? "approve" : "hold", null, "rules_fallback", null,
                List.copyOf(reasons));
    }

    private boolean paidBefore(String source, String destination) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM transfers
                               WHERE source_account_id = :s AND destination_account_id = :d AND status = 'posted')
                """).param("s", source).param("d", destination).query(Boolean.class).single();
    }

    /** Money from a system account (e.g. external funding): internal, not scored by the model. */
    public boolean isInternal(RiskRequest r) {
        return jdbc.sql("SELECT type = 'system' FROM accounts WHERE id = :id")
                .param("id", r.sourceAccountId()).query(Boolean.class).optional().orElse(false);
    }
}
