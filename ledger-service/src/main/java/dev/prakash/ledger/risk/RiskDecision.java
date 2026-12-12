package dev.prakash.ledger.risk;

import java.util.List;

/** The fraud decision for one transfer: approve (post now), hold (reserve, review later) or block (move nothing). */
public record RiskDecision(String decision, Double score, String source, String modelVersion, List<Reason> reasons) {

    public record Reason(String code, String detail) {
    }

    public static RiskDecision approve(String source) {
        return new RiskDecision("approve", null, source, null, List.of());
    }

    public boolean isApprove() {
        return "approve".equals(decision);
    }

    public boolean isHold() {
        return "hold".equals(decision);
    }

    public boolean isBlock() {
        return "block".equals(decision);
    }
}
