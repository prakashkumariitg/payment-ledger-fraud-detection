"""A fake outside bank for payouts:  python scripts/fake_bank.py [--port 8091] [--faults 0.3]

POST /v1/payouts {reference, account, amount, currency} -> {"status": "paid"} | {"status": "refused", "reason": ...}
Keeps a real bank's contract: one payment per reference, and a repeat gets the original answer. Accounts ending in
"-closed" are refused. A --faults share of requests misbehaves: half of those PAY (or refuse) and then lose the
answer, half do nothing (HTTP 500 or silence). GET /v1/ledger returns every reference, its outcome and what was sent.
"""

import argparse
import json
import random
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import ClassVar


class Bank(BaseHTTPRequestHandler):
    outcomes: ClassVar[dict[str, dict]] = {}
    stats: ClassVar[dict[str, int]] = {"requests": 0, "repeats": 0, "answer_lost": 0, "not_processed": 0}
    lock = threading.Lock()
    faults = 0.0
    rng = random.Random(7)
    protocol_version = "HTTP/1.1"

    def log_message(self, *args) -> None:
        pass

    def answer(self, status: int, body: dict) -> None:
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self) -> None:
        with self.lock:
            self.answer(200, {"outcomes": self.outcomes, "stats": self.stats})

    def do_POST(self) -> None:
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        with self.lock:
            self.stats["requests"] += 1
            fault = self.rng.random() < self.faults
            processed = not fault or self.rng.random() < 0.5
            if processed:
                ref = body["reference"]
                if ref in self.outcomes:
                    self.stats["repeats"] += 1
                else:
                    paid = not body["account"].endswith("-closed")
                    self.outcomes[ref] = {"paid": paid, "amount": body["amount"]}
                paid = self.outcomes[ref]["paid"]
                self.stats["answer_lost"] += fault
            else:
                self.stats["not_processed"] += 1
                silent = self.rng.random() < 0.5
        if not fault:
            self.answer(200, {"status": "paid"} if paid else {"status": "refused", "reason": "account_closed"})
        elif processed or silent:
            time.sleep(3)                        # longer than the ledger's 2 s timeout
            self.close_connection = True
        else:
            self.answer(500, {"error": "try later"})


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, default=8091)
    p.add_argument("--faults", type=float, default=0.0)
    a = p.parse_args()
    Bank.faults = a.faults
    print(f"fake bank on http://127.0.0.1:{a.port}, faults {a.faults:.0%}", flush=True)
    ThreadingHTTPServer(("127.0.0.1", a.port), Bank).serve_forever()


if __name__ == "__main__":
    main()
