"""Hand-written fraud rules: the baseline the model must beat, and later the fallback when the model is unavailable.

Each rule targets one fraud pattern and explains itself, so a flagged transfer always has plain-language reasons.
"""

from __future__ import annotations

import math

# (code, test on the features, explanation)
RULES = [
    ("velocity_5m_high", lambda f: f["src_count_5m"] >= 3,
     lambda f: f"{f['src_count_5m']:.0f} transfers from this account in the last 5 minutes."),
    ("large_new_payee", lambda f: f["is_new_payee"] == 1 and _ge(f["amount_vs_src_median"], 5),
     lambda f: f"First transfer to this recipient, {f['amount_vs_src_median']:.0f}x the usual amount."),
    ("many_senders_to_recipient", lambda f: f["dst_distinct_senders_24h"] >= 8,
     lambda f: f"The recipient got money from {f['dst_distinct_senders_24h']:.0f} different people in 24 hours."),
    ("unusual_hour", lambda f: f["src_history_count"] >= 20 and _lt(f["src_hour_share"], 0.02),
     lambda f: "This account rarely sends money at this time of day."),
]


def triggered(features: dict[str, float]) -> list[tuple[str, str]]:
    """The (code, explanation) of every rule this transfer triggers."""
    return [(code, explain(features)) for code, test, explain in RULES if test(features)]


def _ge(x: float, limit: float) -> bool:
    return not math.isnan(x) and x >= limit


def _lt(x: float, limit: float) -> bool:
    return not math.isnan(x) and x < limit
