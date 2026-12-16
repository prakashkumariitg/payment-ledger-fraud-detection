"""Kill the ledger (and with it the outbox relay) in the middle of a load run; check that no event is lost.

    python scripts/outbox_kill_test.py [--rate 100] [--kill-after 25]

Needs: Docker with the dev stack's Redpanda running (../0-dev-platform: docker compose up -d --wait redpanda),
k6, Java 21 and a built jar (ledger-service/target). Uses a brand-new Postgres container and its own topic, so
earlier data can't blur the result.

1. start Postgres + the ledger with the relay and the example consumer on
2. send payments with k6; after --kill-after seconds, kill the ledger process hard (taskkill /F, no shutdown hooks)
3. restart it while k6 keeps sending (requests fail while it is down; that's expected)
4. after k6 ends, wait for the relay and consumer to catch up, then check:
   - no outbox row left unpublished
   - the consumer applied every event exactly once (processed events == outbox rows)
   - the consumer's per-account totals equal the ledger's balances from journal entries, for every account
   - the books pass every invariant (/actuator/ledgeraudit)
   and report duplicates on the topic (re-sends after the crash; harmless, the consumer skipped them).
"""

import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[1]
DOCKER = os.environ.get("DOCKER", "docker")
JAVA = os.environ.get("JAVA", "java")
PG = "cvp-outbox-killtest-pg"
LEDGER = "http://127.0.0.1:8080"


def sql(query: str) -> str:
    return subprocess.run([DOCKER, "exec", PG, "psql", "-U", "dev", "-d", "ledger", "-tAc", query],
                          capture_output=True, text=True, check=True).stdout.strip()


def wait_for(what: str, ok, secs: float = 120) -> None:
    end = time.time() + secs
    while time.time() < end:
        try:
            if ok():
                return
        except (httpx.HTTPError, subprocess.CalledProcessError):
            pass
        time.sleep(1)
    sys.exit(f"timed out waiting for {what}")


def start_ledger(topic: str, log: Path) -> subprocess.Popen:
    env = {**os.environ, "LEDGER_DB_URL": "jdbc:postgresql://localhost:15432/ledger",
           "OUTBOX_RELAY": "true", "LEDGER_CONSUMER": "true"}
    jar = ROOT / "ledger-service" / "target" / "ledger-service-0.0.1-SNAPSHOT.jar"
    proc = subprocess.Popen([JAVA, "-Duser.timezone=UTC", "-jar", str(jar), f"--ledger.outbox.topic={topic}"],
                            env=env, stdout=log.open("a"), stderr=subprocess.STDOUT)
    wait_for("the ledger", lambda: "UP" in httpx.get(f"{LEDGER}/actuator/health", timeout=2).text)
    return proc


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--rate", type=int, default=100)
    p.add_argument("--duration", default="60s")
    p.add_argument("--kill-after", type=float, default=25, help="seconds after the load starts")
    p.add_argument("--k6", default="k6")
    a = p.parse_args()
    topic = f"ledger.transfers.killtest-{int(time.time())}"
    out = ROOT / "load" / "results"
    log = out / "outbox-killtest-ledger.log"
    log.write_text("")

    subprocess.run([DOCKER, "rm", "-f", PG], capture_output=True, check=False)
    subprocess.run([DOCKER, "run", "-d", "--name", PG, "-p", "15432:5432", "-e", "POSTGRES_USER=dev",
                    "-e", "POSTGRES_PASSWORD=devpass", "-e", "POSTGRES_DB=postgres",
                    "-v", f"{ROOT.parent / '0-dev-platform' / 'postgres' / 'init'}:/docker-entrypoint-initdb.d:ro",
                    "pgvector/pgvector:pg16"], capture_output=True, check=True)
    wait_for("postgres", lambda: subprocess.run([DOCKER, "exec", PG, "pg_isready", "-U", "dev", "-d", "ledger"],
                                                capture_output=True, check=False).returncode == 0)
    ledger = start_ledger(topic, log)
    try:
        k6 = subprocess.Popen([a.k6, "run", "--quiet", "-e", f"RATE={a.rate}", "-e", f"DURATION={a.duration}",
                               "-e", "WARMUP=5s", "-e", "ACCOUNTS=500", "-e", "HOT=0", "-e", f"LEDGER_URL={LEDGER}",
                               "-e", f"SUMMARY={out / 'summary-outbox-killtest.json'}",
                               str(ROOT / "load" / "transfers.js")], cwd=ROOT,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        # k6 first creates and funds the accounts, then warms up for 5 s: kill once the load has really started.
        wait_for("k6 to start sending payments", lambda: int(sql("SELECT COUNT(*) FROM transfers")) > 1000, 300)
        time.sleep(a.kill_after)
        before_kill = int(sql("SELECT COUNT(*) FROM outbox"))
        unpublished_at_kill = int(sql("SELECT COUNT(*) FROM outbox WHERE published_at IS NULL"))
        subprocess.run(["taskkill", "/PID", str(ledger.pid), "/F"], capture_output=True, check=False)
        ledger.wait()
        killed_at = time.time()
        print(f"killed the ledger hard: {before_kill} events written so far, {unpublished_at_kill} not yet published",
              flush=True)
        ledger = start_ledger(topic, log)
        print(f"restarted after {time.time() - killed_at:.0f} s", flush=True)
        k6.wait()

        wait_for("relay and consumer to catch up", lambda: sql(
            "SELECT (SELECT COUNT(*) FROM outbox WHERE published_at IS NULL) = 0 AND NOT EXISTS (SELECT 1 FROM outbox o"
            " WHERE NOT EXISTS (SELECT 1 FROM consumer_processed_events p WHERE p.event_id = o.event_id))") == "t")
        events = int(sql("SELECT COUNT(*) FROM outbox"))
        processed = int(sql("SELECT COUNT(*) FROM consumer_processed_events"))
        mismatched = sql("""
            SELECT COUNT(*) FROM (
              SELECT a.id, COALESCE(SUM(CASE WHEN e.direction = 'credit' THEN e.amount ELSE -e.amount END), 0) AS bal
                FROM accounts a LEFT JOIN journal_entries e ON e.account_id = a.id GROUP BY a.id) l
            LEFT JOIN consumer_account_activity c ON c.account_id = l.id
             WHERE COALESCE(c.credited - c.debited, 0) <> l.bal""")
        table = subprocess.run([DOCKER, "exec", "cvp-redpanda", "rpk", "topic", "describe", topic, "-p"],
                               capture_output=True, text=True, check=False).stdout.splitlines()
        # PARTITION LEADER EPOCH REPLICAS LOG-START-OFFSET HIGH-WATERMARK: messages = sum of high watermarks
        on_topic = sum(int(line.split()[-1]) for line in table[1:] if line.strip()) if table else -1
        audit = httpx.get(f"{LEDGER}/actuator/ledgeraudit", timeout=60).json()

        checks = {
            "no event left unpublished": int(sql("SELECT COUNT(*) FROM outbox WHERE published_at IS NULL")) == 0,
            f"consumer applied every event exactly once ({processed} == {events})": processed == events,
            f"consumer totals equal ledger balances for every account ({mismatched} mismatched)": mismatched == "0",
            "books consistent (all invariants)": audit["consistent"],
        }
        print(f"events {events}; messages on the topic {on_topic} (duplicates from re-sends: "
              f"{on_topic - events if on_topic >= 0 else 'unknown'})")
        for name, ok in checks.items():
            print(f"  {'OK  ' if ok else 'FAIL'} {name}")
        result = {"at": time.strftime("%Y-%m-%d %H:%M"), "rate": a.rate, "events": events,
                  "unpublished_at_kill": unpublished_at_kill, "on_topic": on_topic, "processed": processed,
                  "mismatched_accounts": int(mismatched), "checks_passed": all(checks.values())}
        with (out / "outbox-killtest.jsonl").open("a", encoding="utf-8") as f:
            f.write(json.dumps(result) + "\n")
        sys.exit(0 if all(checks.values()) else 1)
    finally:
        ledger.terminate()
        ledger.wait()
        subprocess.run([DOCKER, "rm", "-f", PG], capture_output=True, check=False)


if __name__ == "__main__":
    main()
