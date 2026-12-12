"""Live feature history in Redis, shared by every instance of the service and kept across restarts.

The same history FeatureState keeps in memory, stored in Redis structures. Features are computed by the same
`features.compute` function, so live features match training (a parity test checks it number for number).

Per account (prefix `rf:`):
  sent:{acc}    sorted set (score = time) of "transfer|amount|recipient", last 24 h
  recv:{acc}    sorted set of "transfer|sender", last 24 h
  amounts:{acc} list of the last 50 amounts sent
  payees:{acc}  set of recipients ever paid
  hours:{acc}   hash hour → transfers sent in that hour
  hist:{acc}    number of transfers sent
  scored:{trf}  the response already given for this transfer (24 h): retries get the same answer and are
                recorded once
"""

from __future__ import annotations

import redis

from risk_service.features import DAY, MEDIAN_OF_LAST, Transfer, compute, hour_of

TWO_DAYS = 2 * 86400


class RedisFeatureState:
    def __init__(self, client: redis.Redis, prefix: str = "rf:") -> None:
        self.r = client
        self.p = prefix

    def features(self, t: Transfer) -> dict[str, float]:
        """One pipelined round trip: everything the features need, then the shared arithmetic."""
        p, lo = self.p, t.ts - DAY
        pipe = self.r.pipeline(transaction=False)
        pipe.zrangebyscore(f"{p}sent:{t.source}", lo, t.ts, withscores=True)
        pipe.zrangebyscore(f"{p}recv:{t.destination}", lo, t.ts, withscores=True)
        pipe.lrange(f"{p}amounts:{t.source}", 0, -1)
        pipe.sismember(f"{p}payees:{t.source}", t.destination)
        pipe.hgetall(f"{p}hours:{t.source}")
        pipe.get(f"{p}hist:{t.source}")
        sent, received, amounts, known, hours, history = pipe.execute()

        def split(member: str | bytes) -> list[str]:
            return (member.decode() if isinstance(member, bytes) else member).split("|")

        sent_window = [(ts, int(split(m)[1]), split(m)[2]) for m, ts in sent]
        received_window = [(ts, split(m)[1]) for m, ts in received]
        hour_counts = [0] * 24
        for h, n in hours.items():
            hour_counts[int(h)] = int(n)
        return compute(t, sent=sent_window, received=received_window, recent_amounts=[int(a) for a in amounts],
                       known_payee=bool(known), hour_counts=hour_counts, history=int(history or 0))

    def update(self, t: Transfer) -> None:
        """One pipelined round trip, applied atomically (MULTI/EXEC)."""
        p = self.p
        pipe = self.r.pipeline(transaction=True)
        sent, recv = f"{p}sent:{t.source}", f"{p}recv:{t.destination}"
        pipe.zadd(sent, {f"{t.transfer_id}|{t.amount}|{t.destination}": t.ts})
        pipe.zremrangebyscore(sent, "-inf", f"({t.ts - DAY}")        # same pruning as FeatureState
        pipe.expire(sent, TWO_DAYS)
        pipe.zadd(recv, {f"{t.transfer_id}|{t.source}": t.ts})
        pipe.zremrangebyscore(recv, "-inf", f"({t.ts - DAY}")
        pipe.expire(recv, TWO_DAYS)
        pipe.lpush(f"{p}amounts:{t.source}", t.amount)
        pipe.ltrim(f"{p}amounts:{t.source}", 0, MEDIAN_OF_LAST - 1)
        pipe.sadd(f"{p}payees:{t.source}", t.destination)
        pipe.hincrby(f"{p}hours:{t.source}", str(hour_of(t.ts)), 1)
        pipe.incr(f"{p}hist:{t.source}")
        pipe.execute()

    def remember_response(self, transfer_id: str, response_json: str) -> bool:
        """Stores the answer for this transfer unless one exists. True if this call stored it (first scoring)."""
        return bool(self.r.set(f"{self.p}scored:{transfer_id}", response_json, nx=True, ex=86400))

    def previous_response(self, transfer_id: str) -> str | None:
        value = self.r.get(f"{self.p}scored:{transfer_id}")
        return value.decode() if isinstance(value, bytes) else value
