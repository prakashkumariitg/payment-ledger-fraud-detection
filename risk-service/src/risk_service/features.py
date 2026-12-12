"""Fraud features computed from the transfer stream, using only the past.

One `FeatureState` is fed transfers in time order. For each transfer, `features()` is called BEFORE `update()`,
so a transfer never sees itself or anything after it. Training replays the historical stream through this class;
the live service (Day 13) uses the same class, so training and serving compute features identically (no
training-serving skew).

Only what the ledger knows is used: who sent how much to whom, and when. The simulator's hidden account profiles
(typical amount, active hours) are deliberately not used; production wouldn't have them.
"""

from __future__ import annotations

import math
import statistics
from collections import defaultdict, deque
from dataclasses import dataclass

FIVE_MIN, HOUR, DAY = 300.0, 3600.0, 86400.0
MEDIAN_OF_LAST = 50          # amounts kept per sender for the "usual amount"

FEATURE_NAMES = [
    "log_amount",
    "src_count_5m", "src_count_1h", "src_count_24h",
    "src_amount_1h", "src_amount_24h",
    "amount_vs_src_median",
    "is_new_payee",
    "src_distinct_payees_24h",
    "dst_count_24h", "dst_distinct_senders_24h",
    "hour", "src_hour_share",
    "src_history_count",
]


@dataclass(frozen=True)
class Transfer:
    transfer_id: str
    ts: float                 # seconds since the epoch (UTC)
    source: str
    destination: str
    amount: int               # paise


def compute(t: Transfer, *, sent, received, recent_amounts, known_payee: bool, hour_counts,
            history: int) -> dict[str, float]:
    """THE feature arithmetic, shared by the in-memory state (training) and the Redis state (live service), so
    both compute features identically. Inputs are the sender's and recipient's last-24-h windows (oldest first),
    the sender's recent amounts, whether the recipient was paid before, per-hour counts and the history count."""
    count_5m = amount_1h = count_1h = 0
    for ts, amount, _ in reversed(sent):           # newest first: stop once outside the hour
        age = t.ts - ts
        if age > HOUR:
            break
        count_1h += 1
        amount_1h += amount
        if age <= FIVE_MIN:
            count_5m += 1
    median = statistics.median(recent_amounts) if recent_amounts else math.nan
    hour = hour_of(t.ts)
    hour_share = (sum(hour_counts[(hour + d) % 24] for d in (-1, 0, 1)) / history) if history else math.nan
    return {
        "log_amount": math.log10(t.amount),
        "src_count_5m": count_5m,
        "src_count_1h": count_1h,
        "src_count_24h": len(sent),
        "src_amount_1h": amount_1h,
        "src_amount_24h": sum(a for _, a, _ in sent),
        "amount_vs_src_median": t.amount / median if recent_amounts else math.nan,
        "is_new_payee": float(not known_payee),
        "src_distinct_payees_24h": len({d for _, _, d in sent}),
        "dst_count_24h": len(received),
        "dst_distinct_senders_24h": len({s for _, s in received}),
        "hour": hour,
        "src_hour_share": hour_share,        # share of the sender's past transfers within ±1 h of this hour
        "src_history_count": history,
    }


class FeatureState:
    """Rolling per-account history. Memory is bounded: windows keep 24 h, medians keep the last 50 amounts."""

    def __init__(self) -> None:
        self._sent: dict[str, deque[tuple[float, int, str]]] = defaultdict(deque)   # (ts, amount, dst), last 24 h
        self._received: dict[str, deque[tuple[float, str]]] = defaultdict(deque)    # (ts, src), last 24 h
        self._amounts: dict[str, deque[int]] = defaultdict(lambda: deque(maxlen=MEDIAN_OF_LAST))
        self._payees: dict[str, set[str]] = defaultdict(set)
        self._hours: dict[str, list[int]] = defaultdict(lambda: [0] * 24)
        self._history: dict[str, int] = defaultdict(int)

    def features(self, t: Transfer) -> dict[str, float]:
        """Features for `t` from transfers strictly before it. Only drops history older than 24 h, which no
        later transfer can need because transfers arrive in time order."""
        hours = self._hours.get(t.source)
        return compute(
            t,
            sent=self._prune(self._sent.get(t.source), t.ts),
            received=self._prune(self._received.get(t.destination), t.ts),
            recent_amounts=self._amounts.get(t.source, ()),
            known_payee=t.destination in self._payees.get(t.source, ()),
            hour_counts=hours or [0] * 24,
            history=self._history.get(t.source, 0),
        )

    def update(self, t: Transfer) -> None:
        """Adds `t` to the history. Call after scoring it."""
        self._sent[t.source].append((t.ts, t.amount, t.destination))
        self._received[t.destination].append((t.ts, t.source))
        self._amounts[t.source].append(t.amount)
        self._payees[t.source].add(t.destination)
        self._hours[t.source][hour_of(t.ts)] += 1
        self._history[t.source] += 1

    @staticmethod
    def _prune(window: deque | None, now: float) -> deque:
        if window is None:
            return deque()
        while window and now - window[0][0] > DAY:
            window.popleft()
        return window


def hour_of(ts: float) -> int:
    return int(ts // HOUR) % 24          # UTC hour; the simulator's clock is UTC as well
