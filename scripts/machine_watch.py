"""Was the machine quiet while we measured? Every timing number should carry its own evidence.

Why: on 14 and 16 Dec some load tests overlapped another project's C++ builds and benchmarks on the same laptop,
and nothing in the results showed it.

How it decides (calibrated on this laptop, 16 Dec 2026, 8 cores / 16 threads):
- Competing programs show up as PROCESSES. Every 10 s, the CPU of every process that is not the system under test
  (the measuring process and its children, e.g. k6; whatever listens on the given ports, e.g. the ledger and the
  risk service; Docker's VM and port relay; the Windows kernel) is summed: "named other".
- Builds launch compiler after compiler, each living a few seconds, which a 10 s scan can miss. So new processes
  are counted every second (listing process ids costs ~0.2 ms): "spawned".
- "Total minus the system under test" is NOT used to decide: Docker's VM accounting is off in both directions
  (idle: processes summed to 15.3% of a 10.6% total; at 200/s: ~7 points of the total belonged to no process, half
  of it interrupt/DPC time from the network traffic the test itself creates). It's recorded as "unaccounted".

Quiet = named other avg <= 5% of the machine, no 10 s window above 15%, and few spawned processes.
Idle reads ~2-3% (screen compositor, Task Manager); one busy background core adds 6.25%.

As a wrapper (also takes the timing lock):
    python scripts/machine_watch.py --label risk-bench --sut-port 8090 -- python risk-service/scripts/bench.py
In code:
    with MachineWatch(sut_ports=[8080, 8090]) as watch:
        ...
    watch.report()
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

SUT_NAMES = {"k6.exe", "k6", "vmmem", "vmmemwsl", "wslrelay.exe", "com.docker.backend.exe"}
KERNEL_NAMES = {"system", "secure system", "registry", "memcompression", "memory compression", "interrupts"}
NAMED_AVG = 5.0       # % of the machine, mean of the 10 s windows
NAMED_PEAK = 15.0     # % of the machine, worst 10 s window
SPAWN_PER_MIN = 10.0  # new non-test processes per minute (calibrated: idle ~2-5; a build-like burst ~100)
CRITERIA = f"other processes avg <= {NAMED_AVG:g}%, worst 10 s <= {NAMED_PEAK:g}%, <= {SPAWN_PER_MIN:g} new/min"


class MachineWatch:
    def __init__(self, sut_ports=(), sut_pids=(), interval: float = 1.0, scan_every: int = 10):
        self.sut_ports, self.extra_pids = set(sut_ports), set(sut_pids)
        self.interval, self.scan_every = interval, scan_every
        self.ncpu = psutil.cpu_count() or 1
        self.ticks: list[dict] = []       # every second: total, interrupt+dpc
        self.windows: list[dict] = []     # every 10 s: named other processes
        self.spawned: list[str] = []      # names of new processes that aren't part of the test
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)

    def _sut_pids(self) -> set[int]:
        roots = set(self.extra_pids) | {os.getpid()}
        try:
            for c in psutil.net_connections(kind="tcp"):
                if c.status == psutil.CONN_LISTEN and c.laddr and c.laddr.port in self.sut_ports and c.pid:
                    roots.add(c.pid)
        except psutil.AccessDenied:
            pass
        pids = set(roots)
        for root in roots:
            try:
                proc = psutil.Process(root)
                pids |= {c.pid for c in proc.children(recursive=True)}
                if root != os.getpid():       # a launcher (e.g. the venv's python.exe) owns the listener's process
                    pids.add(proc.ppid())
            except psutil.NoSuchProcess:
                pass
        return pids

    def _run(self) -> None:
        procs: dict[int, psutil.Process] = {}
        names: dict[int, str] = {}

        def track(pid: int) -> None:
            try:
                p = psutil.Process(pid)
                names[pid] = p.name().lower()
                p.cpu_percent(None)           # prime, so the next scan measures it
                procs[pid] = p
            except (psutil.NoSuchProcess, psutil.AccessDenied):
                names.setdefault(pid, "?")

        for pid in psutil.pids():
            track(pid)
        known = set(psutil.pids())
        psutil.cpu_times_percent(None)
        sut, tick = self._sut_pids(), 0
        while not self._stop.wait(self.interval):
            tick += 1
            sut = self._sut_pids()
            c = psutil.cpu_times_percent(None)
            self.ticks.append({"t": time.time(), "total": 100 - c.idle,
                               "irq_dpc": getattr(c, "interrupt", 0.0) + getattr(c, "dpc", 0.0)})
            now = set(psutil.pids())
            for pid in now - known:
                track(pid)
                name = names.get(pid, "?")
                try:
                    parent_in_test = procs[pid].ppid() in sut if pid in procs else False
                except psutil.NoSuchProcess:
                    parent_in_test = False
                if pid not in sut and not parent_in_test and name not in SUT_NAMES | KERNEL_NAMES:
                    self.spawned.append(name)
            known = now
            if tick % self.scan_every == 0:
                other, test = {}, 0.0
                for pid, p in list(procs.items()):
                    try:
                        cpu = p.cpu_percent(None) / self.ncpu
                    except (psutil.NoSuchProcess, psutil.AccessDenied):
                        procs.pop(pid, None)
                        continue
                    name = names.get(pid, "?")
                    if pid in sut or name in SUT_NAMES:
                        test += cpu
                    elif pid != 0 and name not in KERNEL_NAMES and cpu > 0:
                        other[name] = other.get(name, 0.0) + cpu
                window = self.ticks[-self.scan_every:]
                self.windows.append({"t": time.time(), "other": sum(other.values()), "test": test,
                                     "total": statistics.fmean(s["total"] for s in window),
                                     "irq_dpc": statistics.fmean(s["irq_dpc"] for s in window),
                                     "top": sorted(other.items(), key=lambda kv: -kv[1])[:3]})

    def __enter__(self):
        self._thread.start()
        return self

    def __exit__(self, *exc):
        self._stop.set()
        self._thread.join()

    def report(self) -> dict:
        if not self.windows:
            return {"quiet": None, "windows": 0}
        minutes = max(len(self.ticks), 1) / 60
        avg = statistics.fmean(w["other"] for w in self.windows)
        worst = max(self.windows, key=lambda w: w["other"])
        by_name: dict[str, float] = {}
        for w in self.windows:
            for n, cpu in w["top"]:
                by_name[n] = by_name.get(n, 0.0) + cpu / len(self.windows)
        spawned: dict[str, int] = {}
        for n in self.spawned:
            spawned[n] = spawned.get(n, 0) + 1
        spawn_rate = len(self.spawned) / minutes
        total = statistics.fmean(w["total"] for w in self.windows)
        test = statistics.fmean(w["test"] for w in self.windows)
        return {
            "quiet": avg <= NAMED_AVG and worst["other"] <= NAMED_PEAK and spawn_rate <= SPAWN_PER_MIN,
            "windows": len(self.windows), "cores": self.ncpu,
            "other_avg": round(avg, 1), "other_worst_10s": round(worst["other"], 1),
            "other_worst_at": time.strftime("%H:%M:%S", time.localtime(worst["t"])),
            "other_worst_top": [[n, round(c, 1)] for n, c in worst["top"]],
            "top_other": [[n, round(c, 1)] for n, c in sorted(by_name.items(), key=lambda kv: -kv[1])[:5]],
            "spawned_per_min": round(spawn_rate, 1),
            "spawned_top": sorted(spawned.items(), key=lambda kv: -kv[1])[:5],
            "total_avg": round(total, 1), "test_avg": round(test, 1),
            "irq_dpc_avg": round(statistics.fmean(w["irq_dpc"] for w in self.windows), 1),
            "unaccounted_avg": round(total - test - avg, 1),   # informational only, see the module docstring
        }


def describe(r: dict) -> str:
    if r.get("quiet") is None:
        return "machine: too short to judge"
    head = "machine quiet" if r["quiet"] else "MACHINE NOT QUIET"
    top = ", ".join(f"{n} {c}%" for n, c in r["top_other"][:3]) or "none"
    spawned = ", ".join(f"{n} x{k}" for n, k in r["spawned_top"][:3]) or "none"
    return (f"{head}: other processes avg {r['other_avg']}%, worst 10 s {r['other_worst_10s']}% at "
            f"{r['other_worst_at']} (busiest: {top}); new processes {r['spawned_per_min']}/min ({spawned}); "
            f"test itself {r['test_avg']}% of the machine")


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
