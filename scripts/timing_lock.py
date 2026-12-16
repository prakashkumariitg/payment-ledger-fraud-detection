"""One timed measurement at a time on this machine, across projects and sessions.

A lock file (default C:/dev/cv-projects/.timing-lock, or $TIMING_LOCK) that anything measuring time takes first:
load tests, benchmarks, latency scripts. Another measurement that finds it waits. It's a courtesy between tools
that use it; builds and tests that don't use it are caught instead by machine_watch.py's CPU record.

The file holds JSON: owner, purpose, pid, started. A lock whose process is gone, or that is older than 3 hours,
is stale and taken over. Created with O_EXCL, so two measurements can't both take it.

    with TimingLock(owner="ledger repo", purpose="load test 200/s"):
        ...
"""

import json
import os
import time
from pathlib import Path

import psutil

LOCK = Path(os.environ.get("TIMING_LOCK", Path(__file__).resolve().parents[2] / ".timing-lock"))
STALE_AFTER_S = 3 * 3600


class TimingLock:
    def __init__(self, owner: str, purpose: str, wait_s: float = 1800, path: Path = LOCK):
        self.owner, self.purpose, self.wait_s, self.path = owner, purpose, wait_s, Path(path)

    def _read(self) -> dict | None:
        try:
            return json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None                       # gone, or being written right now

    def __enter__(self):
        start, last_note = time.monotonic(), 0.0
        while True:
            try:
                fd = os.open(self.path, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
            except FileExistsError:
                held = self._read()
                if held and (not psutil.pid_exists(held.get("pid", -1))
                             or time.time() - held.get("started", 0) > STALE_AFTER_S):
                    print(f"timing lock: taking over a stale lock from {held.get('owner')} (pid {held.get('pid')})",
                          flush=True)
                    self.path.unlink(missing_ok=True)
                    continue
                waited = time.monotonic() - start
                if waited > self.wait_s:
                    raise SystemExit(f"timing lock still held after {waited:.0f} s: {held}") from None
                if waited - last_note >= 60 or last_note == 0:
                    who = f"{held.get('owner')}: {held.get('purpose')}" if held else "someone"
                    print(f"timing lock: waiting for {who}", flush=True)
                    last_note = max(waited, 1e-9)
                time.sleep(5)
                continue
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump({"owner": self.owner, "purpose": self.purpose, "pid": os.getpid(),
                           "started": time.time(), "started_at": time.strftime("%Y-%m-%d %H:%M:%S")}, f)
            return self

    def __exit__(self, *exc):
        held = self._read()
        if held and held.get("pid") == os.getpid():
            self.path.unlink(missing_ok=True)
