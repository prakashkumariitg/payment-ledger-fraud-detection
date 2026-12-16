"""Was the machine quiet while we measured? Records CPU use during a timed run, split into the system under test
and everything else, so every timing number carries its own evidence.

Why: on 14 and 16 Dec some load tests overlapped another project's C++ builds and benchmarks on the same laptop,
and nothing in the results showed it. "Other CPU" is total CPU minus the system under test, so it also counts
short-lived processes (compilers) that a per-process listing misses.

As a wrapper (also takes the timing lock):
    python scripts/machine_watch.py --label risk-bench --sut-port 8090 -- python risk-service/scripts/bench.py
In code:
    with MachineWatch(sut_ports=[8080, 8090]) as watch:
        ...
    watch.report()   # {"quiet": True, "other_avg": 0.8, "other_p95": 2.1, "top_other": [...], ...}

Percentages are of the WHOLE machine (all logical cores), so one busy core on a 16-thread laptop is 6.25%.
"""

import argparse
import json
import os
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

import psutil

# Always part of the system under test: k6 generates the load.
SUT_NAMES = {"com.docker.backend.exe", "k6.exe", "k6"}
# Docker's VM: Postgres and Redis run inside it, so it's part of the system under test. Its CPU IS in Windows'
# total (tested 16 Dec: Postgres busy on one core raised the total by ~6 points), so it's subtracted with the rest;
# reported separately so a run shows how much of the work was the database.
VM_NAMES = {"vmmem", "vmmemwsl"}
# Calibrated on this laptop (8 cores / 16 threads), 16 Dec: an idle machine reads 5-7% "other" (screen compositor,
# Task Manager, Windows, the watcher's own scans); one busy background core adds 6.25%; a C++ build adds 50-100%.
QUIET_AVG = 10.0    # other CPU, mean over the run, % of the machine: catches even one busy background core
QUIET_P95 = 25.0    # other CPU, 95th percentile of 1-second samples: allows brief blips, not a build


class MachineWatch:
    def __init__(self, sut_ports=(), sut_pids=(), interval: float = 1.0):
        self.sut_ports, self.extra_pids, self.interval = set(sut_ports), set(sut_pids), interval
        self.ncpu = psutil.cpu_count() or 1
        self.samples: list[dict] = []
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)

    def _sut_pids(self) -> set[int]:
        pids = set(self.extra_pids) | {os.getpid()}
        for root in list(pids):
            try:
                pids |= {c.pid for c in psutil.Process(root).children(recursive=True)}
            except psutil.NoSuchProcess:
                pass
        try:
            for c in psutil.net_connections(kind="tcp"):
                if c.status == psutil.CONN_LISTEN and c.laddr and c.laddr.port in self.sut_ports and c.pid:
                    pids.add(c.pid)
                    pids |= {ch.pid for ch in psutil.Process(c.pid).children(recursive=True)}
        except (psutil.AccessDenied, psutil.NoSuchProcess):
            pass
        return pids

    def _run(self) -> None:
        # Asking Windows for one process's CPU time costs ~4 ms, so all ~340 processes every second cost ~4% of the
        # machine and slowed sampling to one per 2.3 s. Every second: total CPU and the few processes under test
        # ("other" = total - under test, which also catches short-lived compilers). Every 10 s: one full scan, only
        # to NAME the busy processes (each figure is that process's average over the 10 s).
        procs: dict[int, psutil.Process] = {}

        def cpu_of(pid: int) -> float | None:
            try:
                p = procs.get(pid) or procs.setdefault(pid, psutil.Process(pid))
                return p.cpu_percent(None) / self.ncpu
            except (psutil.NoSuchProcess, psutil.AccessDenied):
                procs.pop(pid, None)
                return None

        def scan() -> list[tuple[str, float]]:
            names: dict[str, float] = {}
            for p in psutil.process_iter(["name"]):
                if p.pid == 0 or p.pid in sut or p.pid in vm:
                    continue
                name = (p.info["name"] or "?").lower()
                if name in SUT_NAMES or name in VM_NAMES:
                    continue
                try:
                    cpu = p.cpu_percent(None) / self.ncpu
                except (psutil.NoSuchProcess, psutil.AccessDenied):
                    continue
                if cpu > 0:
                    names[name] = names.get(name, 0.0) + cpu
            return sorted(names.items(), key=lambda kv: -kv[1])[:5]

        vm = {p.pid for p in psutil.process_iter(["name"]) if (p.info["name"] or "").lower() in VM_NAMES}
        sut = (self._sut_pids() | {p.pid for p in psutil.process_iter(["name"])
                                   if (p.info["name"] or "").lower() in SUT_NAMES}) - vm
        psutil.cpu_percent(None)
        for pid in sut | vm:
            cpu_of(pid)
        scan()                                     # prime per-process counters for the first window
        tick, window = 0, []
        while not self._stop.wait(self.interval):
            tick += 1
            # k6 and services may start after the watch does: refresh every second (~30 ms)
            sut = (self._sut_pids() | {p.pid for p in psutil.process_iter(["name"])
                                       if (p.info["name"] or "").lower() in SUT_NAMES}) - vm
            total = psutil.cpu_percent(None)
            sut_cpu = sum(c for pid in sut if (c := cpu_of(pid)) is not None)
            vm_cpu = sum(c for pid in vm if (c := cpu_of(pid)) is not None)
            self.samples.append({"t": time.time(), "total": total, "sut": min(sut_cpu, total), "vm": vm_cpu,
                                 "other": max(0.0, total - sut_cpu - vm_cpu), "top": []})
            window.append(self.samples[-1])
            if tick % 10 == 0:
                top = scan()
                for s in window:                   # every sample in the window gets the window's attribution
                    s["top"] = top
                window = []

    def __enter__(self):
        self._thread.start()
        return self

    def __exit__(self, *exc):
        self._stop.set()
        self._thread.join()

    def report(self) -> dict:
        if not self.samples:
            return {"quiet": None, "samples": 0}
        other = [s["other"] for s in self.samples]
        p95 = statistics.quantiles(other, n=20)[-1] if len(other) >= 2 else other[0]
        peak = max(self.samples, key=lambda s: s["other"])
        names: dict[str, float] = {}
        for s in self.samples:
            for name, cpu in s["top"]:
                names[name] = names.get(name, 0.0) + cpu / len(self.samples)
        avg = statistics.fmean(other)
        return {
            "quiet": avg <= QUIET_AVG and p95 <= QUIET_P95,
            "samples": len(self.samples), "cores": self.ncpu,
            "total_avg": round(statistics.fmean(s["total"] for s in self.samples), 1),
            "sut_avg": round(statistics.fmean(s["sut"] for s in self.samples), 1),
            "docker_vm_avg": round(statistics.fmean(s.get("vm", 0.0) for s in self.samples), 1),
            "other_avg": round(avg, 1), "other_p95": round(p95, 1), "other_peak": round(peak["other"], 1),
            "other_peak_at": time.strftime("%H:%M:%S", time.localtime(peak["t"])),
            "other_peak_top": [[n, round(c, 1)] for n, c in peak["top"]],
            "top_other": [[n, round(c, 1)] for n, c in sorted(names.items(), key=lambda kv: -kv[1])[:5]],
        }


def describe(r: dict) -> str:
    if r.get("quiet") is None:
        return "machine: no samples"
    head = "machine quiet" if r["quiet"] else "MACHINE NOT QUIET"
    top = ", ".join(f"{n} {c}%" for n, c in r["top_other"][:3]) or "none"
    return (f"{head}: other CPU avg {r['other_avg']}%, p95 {r['other_p95']}%, peak {r['other_peak']}% at "
            f"{r['other_peak_at']} (busiest others: {top}); system under test {r['sut_avg']}% + Docker VM "
            f"{r['docker_vm_avg']}%")


def main() -> None:
    from timing_lock import TimingLock

    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--label", required=True)
    p.add_argument("--sut-port", type=int, action="append", default=[])
    p.add_argument("cmd", nargs=argparse.REMAINDER)
    a = p.parse_args()
    cmd = a.cmd[1:] if a.cmd[:1] == ["--"] else a.cmd
    with TimingLock(owner="ledger repo", purpose=a.label):
        proc = subprocess.Popen(cmd)
        with MachineWatch(sut_ports=a.sut_port, sut_pids=[proc.pid]) as watch:
            code = proc.wait()
    r = watch.report()
    print(describe(r), flush=True)
    out = Path(__file__).resolve().parents[1] / "load" / "results" / "machine-runs.jsonl"
    with out.open("a", encoding="utf-8") as f:
        f.write(json.dumps({"label": a.label, "at": time.strftime("%Y-%m-%d %H:%M"), "cmd": cmd,
                            "exit": code, "machine": r}) + "\n")
    sys.exit(code)


if __name__ == "__main__":
    main()
