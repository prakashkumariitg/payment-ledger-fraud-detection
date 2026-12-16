"""One load-test run with reconciliation:  python scripts/loadtest.py --rate 100 --label with-risk

1. audit the live ledger (GET /actuator/ledgeraudit): counts + invariant checks
2. run k6 (load/transfers.js) at a fixed arrival rate
3. audit again and reconcile: every transfer k6 created (and every funding) must be exactly one new row, nothing
   else may appear, replays must create nothing, and the books must still pass every invariant
4. while it runs: hold the machine-wide timing lock (timing_lock.py) and record CPU use (machine_watch.py); a run
   where other processes used the CPU fails the "machine quiet" check, because its latency isn't trustworthy
Appends one JSON line per run to load/results/runs.jsonl.  Needs: pip install -r scripts/requirements.txt
"""

import argparse
import json
import subprocess
import sys
import time
from pathlib import Path
from urllib.parse import urlparse

import httpx

from machine_watch import QUIET_AVG, QUIET_P95, MachineWatch, describe
from timing_lock import TimingLock

ROOT = Path(__file__).resolve().parents[1]


def audit(base: str) -> dict:
    return httpx.get(f"{base}/actuator/ledgeraudit", timeout=120).json()


REASONS = ("timeout", "unreachable", "circuit_open", "server_error", "rejected_our_request", "bad_response")


def fallbacks(base: str) -> dict[str, int]:
    """Cumulative risk fallbacks by reason (the ledger's Micrometer counter)."""
    out = {}
    for reason in REASONS:
        r = httpx.get(f"{base}/actuator/metrics/ledger.risk.fallback", params={"tag": f"reason:{reason}"},
                      timeout=10)
        out[reason] = int(r.json()["measurements"][0]["value"]) if r.status_code == 200 else 0
    return out


def seconds(duration: str) -> float:
    return float(duration[:-1]) * {"s": 1, "m": 60}[duration[-1]]


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--rate", type=int, default=50)
    p.add_argument("--duration", default="60s")
    p.add_argument("--warmup", default="20s")
    p.add_argument("--accounts", type=int, default=4000)
    p.add_argument("--hot", type=int, default=0)
    p.add_argument("--label", required=True, help="e.g. with-risk / without-risk")
    p.add_argument("--ledger", default="http://127.0.0.1:8080")
    p.add_argument("--k6", default="k6")
    a = p.parse_args()

    out = ROOT / "load" / "results"
    out.mkdir(parents=True, exist_ok=True)
    summary_file = out / f"summary-{a.label}-{a.rate}.json"
    with TimingLock(owner="ledger repo", purpose=f"load test {a.label} {a.rate}/s"):
        before, fb_before = audit(a.ledger), fallbacks(a.ledger)
        if not before["consistent"]:
            sys.exit(f"books already inconsistent before the run: {before['violations'][:3]}")
        started = time.time()
        with MachineWatch(sut_ports=[urlparse(a.ledger).port or 80, 8090]) as watch:
            k6 = subprocess.run([a.k6, "run", "--quiet", "-e", f"RATE={a.rate}", "-e", f"DURATION={a.duration}",
                                 "-e", f"WARMUP={a.warmup}", "-e", f"ACCOUNTS={a.accounts}", "-e", f"HOT={a.hot}",
                                 "-e", f"LEDGER_URL={a.ledger}", "-e", f"SUMMARY={summary_file}",
                                 str(ROOT / "load" / "transfers.js")], check=False, cwd=ROOT)  # misses: reported below
        after, fb_after = audit(a.ledger), fallbacks(a.ledger)
    machine = watch.report()

    m = json.loads(summary_file.read_text(encoding="utf-8"))["metrics"]
    count = lambda name: int(m[name]["values"]["count"]) if name in m else 0
    lat = m["http_req_duration{phase:load,name:transfer}"]["values"]
    load_reqs = m.get("http_reqs{phase:load,name:transfer}")
    new_rows = after["transfers"] - before["transfers"]
    expected_rows = count("accounts_funded") + count("transfers_created")
    checks = {
        "books consistent after the run": after["consistent"],
        f"new transfer rows {new_rows} == funded + created {expected_rows}": new_rows == expected_rows,
        "no transfer errors": count("transfer_errors") == 0,
        "target rate delivered (dropped_iterations == 0)": count("dropped_iterations") == 0,
        "k6 thresholds passed": k6.returncode == 0,
        f"machine quiet (other CPU avg <= {QUIET_AVG:g}%, p95 <= {QUIET_P95:g}%)": bool(machine.get("quiet")),
    }
    row = {
        "label": a.label, "rate": a.rate, "duration": a.duration, "accounts": a.accounts, "hot": a.hot,
        "at": time.strftime("%Y-%m-%d %H:%M"), "wall_s": round(time.time() - started),
        "p50_ms": round(lat["med"], 1), "p95_ms": round(lat["p(95)"], 1), "p99_ms": round(lat["p(99)"], 1),
        "max_ms": round(lat["max"], 1),
        # k6's own "rate" divides by the WHOLE test (setup included): divide by the load phase instead
        "achieved_tps": round(load_reqs["values"]["count"] / seconds(a.duration), 1) if load_reqs else None,
        "created": count("transfers_created"), "posted": count("decision_posted"), "held": count("decision_held"),
        "blocked": count("decision_blocked"), "replayed": count("transfers_replayed"),
        "insufficient": count("insufficient_funds"), "errors": count("transfer_errors"),
        "dropped": count("dropped_iterations"),
        "risk_fallbacks": {k: fb_after[k] - fb_before[k] for k in REASONS if fb_after[k] - fb_before[k]},
        "violations": after["violationCount"], "checks_passed": all(checks.values()),
        "machine": machine,
    }
    with (out / "runs.jsonl").open("a", encoding="utf-8") as f:
        f.write(json.dumps(row) + "\n")
    print(f"\n{a.label} @ {a.rate}/s: p50 {row['p50_ms']} ms, p95 {row['p95_ms']}, p99 {row['p99_ms']}, "
          f"achieved {row['achieved_tps']}/s, risk fallbacks {row['risk_fallbacks']}")
    print("  " + describe(machine))
    for name, ok in checks.items():
        print(f"  {'OK  ' if ok else 'FAIL'} {name}")
    sys.exit(0 if all(checks.values()) else 1)


if __name__ == "__main__":
    main()
