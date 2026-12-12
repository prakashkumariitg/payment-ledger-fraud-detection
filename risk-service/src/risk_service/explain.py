"""Plain-language reasons for one decision, from SHAP contributions.

LightGBM's pred_contrib gives, for each feature, how much it pushed THIS transfer's score up or down (in log-odds;
they add up exactly to the model's raw score). The features that pushed it up the most become reasons, each worded
with the transfer's actual value. Global feature importance couldn't do this: it's the same for every transfer.
"""

from __future__ import annotations

import math

MIN_PUSH = 0.25          # log-odds; smaller contributions aren't worth showing to a user
MAX_REASONS = 3


def _inr(paise: float) -> str:
    rupees = f"{paise / 100:,.2f}"                 # 1,234,567.89 → Indian grouping 12,34,567.89
    whole, frac = rupees.split(".")
    digits = whole.replace(",", "")
    if len(digits) > 3:
        head, tail = digits[:-3], digits[-3:]
        head = ",".join([head[max(i - 2, 0):i] for i in range(len(head), 0, -2)][::-1])
        whole = f"{head},{tail}"
    return f"₹{whole}.{frac}"


def _reason(feature: str, f: dict[str, float]) -> tuple[str, str] | None:
    """(code, detail) for a feature that raised the score, or None if its value doesn't make a sensible reason."""
    v = f[feature]
    match feature:
        case "src_count_5m" if v >= 2:
            return "velocity_5m_high", f"{v:.0f} transfers from this account in the last 5 minutes."
        case "src_count_1h" if v >= 3:
            return "velocity_1h_high", f"{v:.0f} transfers from this account in the last hour."
        case "src_count_24h" if v >= 5:
            return "velocity_24h_high", f"{v:.0f} transfers from this account in the last 24 hours."
        case "src_amount_1h" | "src_amount_24h" if v > 0:
            short, window = ("1h", "hour") if feature.endswith("_1h") else ("24h", "24 hours")
            return f"amount_sent_{short}_high", f"{_inr(v)} sent from this account in the last {window}."
        case "amount_vs_src_median" if not math.isnan(v) and v >= 2:
            return "amount_far_above_usual", f"About {v:.0f} times this account's usual payment."
        case "amount_vs_src_median" if math.isnan(v):
            return "no_payment_history", "First payment we have seen from this account."
        case "is_new_payee" if v == 1:
            return "new_payee", "First transfer to this recipient."
        case "src_distinct_payees_24h" if v >= 3:
            return "many_payees_24h", f"Paid {v:.0f} different recipients in the last 24 hours."
        case "dst_distinct_senders_24h" | "dst_count_24h" if f["dst_distinct_senders_24h"] >= 3:
            return ("recipient_many_senders",
                    f"The recipient got money from {f['dst_distinct_senders_24h']:.0f} different people in 24 hours.")
        case "src_hour_share" if not math.isnan(v) and v < 0.05:
            return "unusual_hour_for_account", "This account rarely sends money at this time of day."
        case "hour":
            return "risky_hour", f"Sent at {v:02.0f}:00 UTC, a time when fraud is more common."
        case "src_history_count" if v < 5:
            return "little_history", "This account has little payment history."
        case "log_amount":
            return "large_amount", f"Large amount: {_inr(10 ** v)}."
    return None


def reasons(features: dict[str, float], contributions: list[float], names: list[str]) -> list[dict[str, str]]:
    """Up to 3 reasons, strongest first, from the features that pushed this score up the most."""
    ranked = sorted(zip(names, contributions, strict=False), key=lambda nc: -nc[1])
    out, seen = [], set()
    for name, push in ranked:
        if push < MIN_PUSH or len(out) == MAX_REASONS:
            break
        r = _reason(name, features)
        if r and r[0] not in seen:
            seen.add(r[0])
            out.append({"code": r[0], "detail": r[1]})
    return out
