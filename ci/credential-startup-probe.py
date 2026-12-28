"""Bounded cold-process startup measurements on a disposable installed release fixture.

The caller supplies an existing app-owned, non-mutating UI readiness predicate.
No private files, root, run-as, logcat or external account access is required.
"""
import json
import os
from pathlib import Path
import re
import statistics
import time
import unittest

PACKAGE = "com.decopa.erkvision"
ACTIVITY = PACKAGE + "/dev.jdtech.jellyfin.MainActivity"


def parse_launch(raw):
    def field(name, pattern):
        values = re.findall(r"(?m)^" + re.escape(name) + r":[ \t]*([^\r\n]*)", raw)
        values = [v.strip() for v in values]
        if len(values) != 1 or re.fullmatch(pattern, values[0]) is None:
            raise ValueError("Missing or ambiguous launch field: " + name)
        return values[0]
    if field("Status", r"ok") != "ok" or field("LaunchState", r"COLD") != "COLD":
        raise ValueError("Not a successful cold launch")
    if field("Activity", re.escape(ACTIVITY)) != ACTIVITY:
        raise ValueError("Wrong activity")
    total, wait = (int(field(k, r"[0-9]+")) for k in ("TotalTime", "WaitTime"))
    if min(total, wait) <= 0:
        raise ValueError("Invalid launch time")
    return {"total_ms": total, "wait_ms": wait}


def parse_pss(raw, pid):
    headers = re.findall(r"(?m)^\*\* MEMINFO in pid (\d+) \[([^\]\n]+)\] \*\*\s*$", raw)
    values = re.findall(r"(?m)^\s*TOTAL PSS:\s*(\d+)\b", raw)
    if headers != [(str(pid), PACKAGE)] or len(values) != 1 or int(values[0]) <= 0:
        raise ValueError("Missing or ambiguous target process PSS")
    return int(values[0])


def summarize(samples):
    if len(samples) != 3:
        raise ValueError("Expected three cold-process launches")
    for sample in samples:
        if any(type(sample[k]) is not int or sample[k] <= 0 for k in
               ("pid", "total_ms", "wait_ms", "ready_host_ms", "pss_kib")):
            raise ValueError("Invalid sample")
    return {k: statistics.median(s[k] for s in samples) for k in
            ("total_ms", "wait_ms", "ready_host_ms", "pss_kib")}


def measure(adb, ready, directory, stage):
    if os.environ.get("CI") != "true" or os.environ.get("ANDROID_SERIAL") != "emulator-5554":
        raise RuntimeError("Disposable CI emulator required")
    if stage not in ("baseline", "successor"):
        raise ValueError("Unknown measurement stage")
    if adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() != "1":
        raise RuntimeError("Emulator required")
    sdk = adb("shell", "getprop", "ro.build.version.sdk").stdout.strip()
    abi = adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip()
    if sdk not in ("35", "36") or abi != "x86_64":
        raise RuntimeError("Unexpected fixture platform")
    out = Path(directory) / (stage + "-startup")
    out.mkdir(parents=True, exist_ok=False)
    samples = []
    for i in range(3):
        adb("shell", "am", "force-stop", PACKAGE)
        if adb("shell", "pidof", PACKAGE, check=False).stdout.strip():
            raise RuntimeError("Target process still alive")
        started = time.monotonic_ns()
        launch = adb("shell", "am", "start", "-W", "-n", ACTIVITY, timeout=60).stdout
        (out / f"{i}-launch.txt").write_text(launch)
        timings = parse_launch(launch)
        deadline = time.monotonic() + 60
        while not ready():
            if time.monotonic() >= deadline:
                raise RuntimeError("App-owned readiness not observed")
            time.sleep(1)
        ready_ms = max(1, (time.monotonic_ns() - started) // 1_000_000)
        pid = int(adb("shell", "pidof", PACKAGE).stdout.strip())
        mem = adb("shell", "dumpsys", "meminfo", str(pid), timeout=30).stdout
        (out / f"{i}-meminfo.txt").write_text(mem)
        if adb("shell", "pidof", PACKAGE).stdout.strip() != str(pid):
            raise RuntimeError("Target process changed during measurement")
        samples.append(dict(timings, pid=pid, ready_host_ms=ready_ms, pss_kib=parse_pss(mem, pid)))
        (out / "samples.json").write_text(json.dumps(samples, indent=2) + "\n")
    result = {"stage": stage, "sdk": int(sdk), "abi": abi, "samples": samples,
              "medians": summarize(samples),
              "limits": "Cold process, retained data and warmed filesystem; not cold boot. UI readiness includes host polling; PSS is one snapshot per launch. First migration launch excluded from this median; requires a separate observation. No CPU, physical or causal optimization claim."}
    (out / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
    return result


class Checks(unittest.TestCase):
    def test_launch(self):
        raw = "Status: ok\nLaunchState: COLD\nActivity: " + ACTIVITY + "\nTotalTime: 452\nWaitTime: 479\nComplete\n"
        self.assertEqual(parse_launch(raw), {"total_ms": 452, "wait_ms": 479})
        for bad in (raw.replace("COLD", "WARM"), raw.replace(ACTIVITY, "foreign/.Main"),
                    raw.replace("452", "0"), raw + "TotalTime: 452\n", raw + "Status: error\n"):
            with self.assertRaises(ValueError):
                parse_launch(bad)

    def test_process_pss(self):
        raw = "** MEMINFO in pid 123 [" + PACKAGE + "] **\n TOTAL PSS: 4321 TOTAL RSS: 12345\n"
        self.assertEqual(parse_pss(raw, 123), 4321)
        for bad in (raw.replace(PACKAGE, "foreign"), raw.replace("pid 123", "pid 124"),
                    raw + "TOTAL PSS: 555\n"):
            with self.assertRaises(ValueError):
                parse_pss(bad, 123)

    def test_median(self):
        row = {"pid": 3, "total_ms": 100, "wait_ms": 110, "ready_host_ms": 200, "pss_kib": 400}
        self.assertEqual(summarize([row, dict(row, total_ms=120), dict(row, total_ms=80)])["total_ms"], 100)
        with self.assertRaises(ValueError):
            summarize([row, row])
        with self.assertRaises(ValueError):
            summarize([row, row, dict(row, pss_kib=0)])


if __name__ == "__main__":
    unittest.main(verbosity=2)
