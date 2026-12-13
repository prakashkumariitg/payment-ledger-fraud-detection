"""Sends a few transfers to the running ledger and prints who decided each one:  python scripts/pay.py PHASE N

Used by the resilience demo: the same small payments before, during and after killing the risk service.
"""

import sys
import time
import uuid

import httpx

LEDGER = "http://localhost:8080"
FUNDING = "acc_00000000000000000000000001"


def post(http, path, body):
    r = http.post(path, json=body, headers={"Idempotency-Key": str(uuid.uuid4())})
    r.raise_for_status()
    return r.json()


def main() -> None:
    phase, n = sys.argv[1], int(sys.argv[2])
    with httpx.Client(base_url=LEDGER, timeout=10) as http:
        for _ in range(n):
            # A fresh payer and payee each time, so velocity rules don't fire and blur the demo.
            a = post(http, "/v1/accounts", {"owner_name": "Demo Payer", "currency": "INR"})["id"]
            b = post(http, "/v1/accounts", {"owner_name": "Demo Payee", "currency": "INR"})["id"]
            post(http, "/v1/transfers", {"source_account_id": FUNDING, "destination_account_id": a,
                                         "amount": 10_000_00, "currency": "INR"})
            t0 = time.perf_counter()
            t = post(http, "/v1/transfers", {"source_account_id": a, "destination_account_id": b,
                                             "amount": 500_00, "currency": "INR", "description": phase})
            ms = (time.perf_counter() - t0) * 1000
            print(f"{phase:24s} {t['status']:7s} decided by {t['risk']['source']:15s} {ms:6.1f} ms")
            time.sleep(0.3)


if __name__ == "__main__":
    main()
