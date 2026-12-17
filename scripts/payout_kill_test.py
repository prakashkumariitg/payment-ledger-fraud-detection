"""Kill the ledger again and again while payouts run against a misbehaving bank; check nothing is half-done.

    python scripts/payout_kill_test.py [--payouts 300] [--kills 3] [--faults 0.3]

Needs Docker, Java 21, a built jar and the dev stack's Redpanda. Uses a brand-new Postgres and its own topic.
The bank (scripts/fake_bank.py) refuses some accounts and, for a share of requests, pays and loses the answer, or
does nothing. The ledger is killed hard (taskkill /F) --kills times while payouts are in flight. At the end:
  - every payout is completed or failed
  - the bank paid exactly the completed ones, the right amount, and none that were refunded
  - every customer's balance is right to the paisa; clearing is zero; the books pass every invariant
"""

import argparse
import json
import os
import random
import subprocess
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

import httpx
from outbox_kill_test import DOCKER, JAVA, LEDGER, PG, ROOT, sql, wait_for

FUNDING = "acc_00000000000000000000000001"
CLEARING = "acc_00000000000000000000000002"
BANK = "http://127.0.0.1:8091"


def start_ledger(topic: str, log) -> subprocess.Popen:
    env = {**os.environ, "LEDGER_DB_URL": "jdbc:postgresql://localhost:15432/ledger", "OUTBOX_RELAY": "true",
           "BANK_URL": BANK}
    jar = ROOT / "ledger-service" / "target" / "ledger-service-0.0.1-SNAPSHOT.jar"
    with log.open("a") as out:
        proc = subprocess.Popen([JAVA, "-Duser.timezone=UTC", "-jar", str(jar), f"--ledger.outbox.topic={topic}"],
                                env=env, stdout=out, stderr=subprocess.STDOUT)
    wait_for("the ledger", lambda: "UP" in httpx.get(f"{LEDGER}/actuator/health", timeout=2).text)
    return proc


def post(http: httpx.Client, path: str, body: dict) -> dict:
    """Retries with the SAME idempotency key through kills, as a real client should."""
    key = str(uuid.uuid4())
    for _ in range(120):
        try:
            r = http.post(LEDGER + path, json=body, headers={"Idempotency-Key": key})
            if r.status_code < 300:
                return r.json()
            if r.status_code not in (409, 500, 503):
                sys.exit(f"{path}: {r.status_code} {r.text}")
        except httpx.HTTPError:
            pass
        time.sleep(1)
    sys.exit(f"{path}: gave up")


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--payouts", type=int, default=300)
    p.add_argument("--kills", type=int, default=3)
    p.add_argument("--faults", type=float, default=0.3)
    a = p.parse_args()
    out = ROOT / "load" / "results"
    log = out / "payout-killtest-ledger.log"
    log.write_text("")
    topic = f"ledger.transfers.payout-killtest-{int(time.time())}"
    rng = random.Random(1)

    subprocess.run([DOCKER, "rm", "-f", PG], capture_output=True, check=False)
    subprocess.run([DOCKER, "run", "-d", "--name", PG, "-p", "15432:5432", "-e", "POSTGRES_USER=dev",
                    "-e", "POSTGRES_PASSWORD=devpass", "-e", "POSTGRES_DB=postgres",
                    "-v", f"{ROOT.parent / '0-dev-platform' / 'postgres' / 'init'}:/docker-entrypoint-initdb.d:ro",
                    "pgvector/pgvector:pg16"], capture_output=True, check=True)
    wait_for("postgres", lambda: subprocess.run([DOCKER, "exec", PG, "pg_isready", "-U", "dev", "-d", "ledger"],
                                                capture_output=True, check=False).returncode == 0)
    bank = subprocess.Popen([sys.executable, str(ROOT / "scripts" / "fake_bank.py"), "--faults", str(a.faults)],
                            stdout=subprocess.DEVNULL)
    ledger = start_ledger(topic, log)
    try:
        with httpx.Client(timeout=10) as http, ThreadPoolExecutor(8) as pool:
            users = []
            for i in range(a.payouts):
                # One customer per payout. 1 in 10 can't afford the fee; 1 in 6 gives a closed bank account.
                amount = rng.randint(1_000, 900_000)
                user = post(http, "/v1/accounts", {"owner_name": f"User {i}", "currency": "INR"})["id"]
                funding = amount + (0 if i % 10 == 9 else 5_000)
                post(http, "/v1/transfers", {"source_account_id": FUNDING, "destination_account_id": user,
                                             "amount": funding, "currency": "INR"})
                users.append((user, amount, funding, "HDFC-closed" if i % 6 == 5 else f"HDFC-{i:04d}"))
            made = [pool.submit(post, http, "/v1/payouts", {"source_account_id": u, "amount": amt, "currency": "INR",
                                                            "bank_account": acct}) for u, amt, _, acct in users]
            in_flight = []
            for _ in range(a.kills):
                time.sleep(rng.uniform(3, 6))
                in_flight.append(sql("SELECT state, COUNT(*) FROM payouts WHERE next_attempt_at IS NOT NULL "
                                     "GROUP BY 1 ORDER BY 1").replace("\n", ", "))
                subprocess.run(["taskkill", "/PID", str(ledger.pid), "/F"], capture_output=True, check=False)
                ledger.wait()
                print(f"killed with payouts in flight: {in_flight[-1] or 'none'}", flush=True)
                ledger = start_ledger(topic, log)
            ids = [f.result()["id"] for f in made]
        t0 = time.time()
        wait_for("every payout to finish", lambda: sql(
            "SELECT COUNT(*) FROM payouts WHERE next_attempt_at IS NOT NULL") == "0", 600)
        print(f"all finished {time.time() - t0:.0f} s after the last restart", flush=True)

        state = dict(r.split("|") for r in sql("SELECT id, state FROM payouts").splitlines())
        reasons = sql("SELECT failure_code, COUNT(*) FROM payouts WHERE state='failed' GROUP BY 1").replace("\n", ", ")
        seen = httpx.get(f"{BANK}/v1/ledger").json()
        paid = {ref: o["amount"] for ref, o in seen["outcomes"].items() if o["paid"]}
        expected = {i: amt for i, (_, amt, _, _) in zip(ids, users, strict=True) if state[i] == "completed"}
        balances = dict(r.split("|") for r in sql(
            "SELECT account_id, SUM(CASE direction WHEN 'credit' THEN amount ELSE -amount END) "
            "FROM journal_entries GROUP BY 1").splitlines())
        wrong = sum(int(balances[u]) != funding - (amt + 500 if state[i] == "completed" else 0)
                    for i, (u, amt, funding, _) in zip(ids, users, strict=True))
        audit = httpx.get(f"{LEDGER}/actuator/ledgeraudit", timeout=60).json()
        checks = {
            f"one payout per request ({len(state)} == {a.payouts})": len(state) == a.payouts == len(set(ids)),
            f"the bank paid exactly the {len(expected)} completed payouts, right amounts": paid == expected,
            f"every customer's balance is right ({wrong} wrong)": wrong == 0,
            "clearing is back to zero": balances.get(CLEARING, "0") == "0",
            "books consistent (all invariants)": audit["consistent"],
        }
        print(f"completed {len(expected)}, failed {len(state) - len(expected)} ({reasons}); bank {seen['stats']}")
        for name, ok in checks.items():
            print(f"  {'OK  ' if ok else 'FAIL'} {name}")
        with (out / "payout-killtest.jsonl").open("a", encoding="utf-8") as f:
            f.write(json.dumps({"at": time.strftime("%Y-%m-%d %H:%M"), "payouts": a.payouts, "kills": a.kills,
                                "faults": a.faults, "in_flight_at_kills": in_flight, "completed": len(expected),
                                "failed": reasons, "bank": seen["stats"], "checks_passed": all(checks.values())}) + "\n")
        sys.exit(0 if all(checks.values()) else 1)
    finally:
        ledger.terminate()
        ledger.wait()
        bank.terminate()
        subprocess.run([DOCKER, "rm", "-f", PG], capture_output=True, check=False)


if __name__ == "__main__":
    main()
