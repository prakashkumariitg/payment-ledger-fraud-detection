"""Latency of POST /v1/score over real HTTP:  python scripts/bench.py [--url http://localhost:8090] [--n 1000]

Sends transfers among 200 accounts with advancing timestamps (so Redis holds real histories), one at a time on a
keep-alive connection, after a warm-up. Reports client-side p50/p95/p99/max and the service's own scored_in_ms.
"""

import argparse
import random
import statistics
import time
from datetime import UTC, datetime

import httpx


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://localhost:8090")
    parser.add_argument("--n", type=int, default=1000)
    args = parser.parse_args()
    rng = random.Random(1)
    run = f"{int(time.time()) % 10**6:06d}"

    def request(i: int) -> dict:
        src, dst = rng.sample(range(200), 2)
        return {"transfer_id": f"trf_01JFB{run}{i:015d}", "source_account_id": f"acc_01JFB{src:021d}",
                "destination_account_id": f"acc_01JFB{dst:021d}", "amount": rng.randint(1_000, 2_000_000),
                "currency": "INR", "requested_at": datetime.fromtimestamp(1_790_000_000 + i * 20, UTC).isoformat()}

    with httpx.Client(base_url=args.url, timeout=5) as http:
        for i in range(200):                                   # warm-up
            http.post("/v1/score", json=request(i)).raise_for_status()
        client_ms, server_ms, decisions = [], [], {}
        for i in range(200, 200 + args.n):
            body = request(i)
            t0 = time.perf_counter()
            r = http.post("/v1/score", json=body)
            client_ms.append((time.perf_counter() - t0) * 1000)
            r.raise_for_status()
            data = r.json()
            server_ms.append(data["scored_in_ms"])
            decisions[data["decision"]] = decisions.get(data["decision"], 0) + 1

    def pct(xs: list[float], q: float) -> float:
        return sorted(xs)[min(int(len(xs) * q), len(xs) - 1)]

    for name, xs in (("client round trip", client_ms), ("inside the service", server_ms)):
        print(f"{name:20s} p50 {pct(xs, .5):6.2f} ms  p95 {pct(xs, .95):6.2f}  p99 {pct(xs, .99):6.2f}  "
              f"max {max(xs):6.2f}  mean {statistics.mean(xs):6.2f}")
    print(f"decisions: {decisions}  (n={args.n})")


if __name__ == "__main__":
    main()
