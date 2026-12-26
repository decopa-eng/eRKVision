"""Independent offline verifier for repeated-session resource evidence (not a leak detector)."""
import hashlib
import json
import re
import runpy
import sys
import unittest
import zipfile
from pathlib import Path

base = runpy.run_path(str(Path(__file__).with_name("verify-resource-baseline.py")))
require, raw_stat = base["require"], base["raw_stat"]
METRICS = ("pss_kib", "rss_kib", "native_alloc_kib", "dalvik_alloc_kib", "views", "activities")
MARKER = "PASS five successive local sessions with advancing positions and resource samples"
PACKAGE = "com.decopa.erkvision.debug"


def mem_values(raw, pid):
    headers = re.findall(r"(?m)^\*\* MEMINFO in pid (\d+) \[([^\]]+)\] \*\*[ \t]*$", raw)
    require(headers == [(str(pid), PACKAGE)], "meminfo identity")
    def one(pattern):
        matches = re.findall(pattern, raw, flags=re.M)
        require(len(matches) == 1, "missing/duplicate memory field: " + pattern)
        return int(matches[0])
    def heap(name):
        rows = [line.split()[2:] for line in raw.splitlines()
                if line.strip().startswith(name + " ")]
        rows = [r for r in rows if len(r) == 8 and all(v.isdecimal() for v in r)]
        require(len(rows) == 1, "missing/duplicate heap row: " + name)
        return int(rows[0][6])
    return dict(pss_kib=one(r"^[ \t]*TOTAL PSS:[ \t]*(\d+)\b"),
                native_alloc_kib=heap("Native Heap"), dalvik_alloc_kib=heap("Dalvik Heap"),
                views=one(r"\bViews:[ \t]*(\d+)\b"), activities=one(r"\bActivities:[ \t]*(\d+)\b"))


def reconcile(read, source, digest, prior_source=None):
    r = json.loads(read("resource-retention.json"))
    pack = json.loads(read("packaging.json"))
    prior = json.loads(read("previous-resource.json"))
    require(r["schema_version"] == 1 and r["platform"] == "API35 x86_64 emulator", "schema/platform")
    require(re.fullmatch("[0-9a-f]{40}", source) and r["source"] == pack["source"] == source and prior["source"] == (prior_source or source),
            "source mismatch")
    require(r["prior_baseline_run"] == 51982198607 and prior["installed_file_digest_verified"] is True,
            "previous baseline")
    rows = [x for x in pack["packages"] if x["target"] == "phone" and x["abi"] == "x86_64"]
    apk = r["apk_sha256"]
    require(len(rows) == 1 and re.fullmatch("[0-9a-f]{64}", apk) and
            apk == rows[0]["apk_sha256"] == read("installed-apk.sha256").split()[0], "installed identity")
    require(r["installed_file_digest_verified"] is True, "installed digest unverified")
    require(re.fullmatch("[0-9a-f]{64}", r["fixture_sha256"]), "fixture digest")
    hz, page = r["clock_ticks_per_second"], r["page_size"]
    require(type(hz) is int and hz > 0 and type(page) is int and page >= 1024 and page % 1024 == 0,
            "clock/page size")
    samples, cycles = r["samples"], r["cycles"]
    require(len(samples) == 16 and len(cycles) == 5, "sample/cycle count")
    require([x["phase"] for x in samples] == ["idle"] + ["playing", "close_3s", "close_15s"]*5, "phases")
    require(len({(x["pid"], x["start_ticks"]) for x in samples}) == 1, "process changed")
    for i, sample in enumerate(samples):
        stat = raw_stat(read(f"retention-{i:02d}-stat.txt"))
        observed = dict(stat, **mem_values(read(f"retention-{i:02d}-meminfo.txt"), stat["pid"]))
        observed["rss_kib"] = stat["rss_pages"]*page//1024
        require(all(type(sample[k]) is int and sample[k] == v for k,v in observed.items()), "raw counter mismatch")
        require(type(sample["monotonic_ns"]) is int and sample["monotonic_ns"] > 0 and
                type(sample["stat_probe_ns"]) is int and sample["stat_probe_ns"] > 0, "probe times")
    for a,b in zip(samples,samples[1:]):
        require(b["monotonic_ns"] > a["monotonic_ns"] and b["user_ticks"] >= a["user_ticks"] and
                b["kernel_ticks"] >= a["kernel_ticks"], "nonmonotonic counters")
    previous = 0
    for i,c in enumerate(cycles,1):
        require(c["index"] == i and c["previous_position_ms"] == previous, "cycle chain")
        require(all(type(c[k]) is int for k in ("previous_position_ms","playing_position_ms","closed_position_ms"))
                and c["playing_position_ms"] >= previous+3000 and c["closed_position_ms"] >= c["playing_position_ms"],
                "position progression")
        require(isinstance(c["profile_id"], str) and c["profile_id"] and
                re.fullmatch("[0-9a-f]{64}", c["media_identity"]), "cycle identity")
        previous = c["closed_position_ms"]
    require(len({(c["profile_id"], c["media_identity"]) for c in cycles}) == 1, "profile/media changed")
    log = read("resource-retention.txt").splitlines()
    require(log.count(MARKER) == 1, "completion marker")
    expected = [f"Observed completed cycle {c['index']} position {c['closed_position_ms']}" for c in cycles]
    require([l for l in log if l.startswith("Observed completed cycle ")] == expected, "cycle log mismatch")
    result = {}
    for k in METRICS:
        late = [samples[i][k] for i in (3,6,9,12,15)]
        result[k] = dict(idle=samples[0][k], after_close_15s=late,
                         last_minus_first_close=late[-1]-late[0],
                         last_minus_idle=late[-1]-samples[0][k])
    require(r["retention"] == result, "derived trend mismatch")
    return dict(source=source, apk_sha256=apk, archive_sha256=digest, fixture_sha256=r["fixture_sha256"],
                sample_count=16, raw_records=32, completed_cycles=5, retention=result,
                limits="Raw counters and reported progress/log consistency reconciled; no independent UI execution, timing calibration, leak diagnosis or optimization claim.")


def verify(path, digest, source):
    require(hashlib.sha256(path.read_bytes()).hexdigest() == digest, "archive digest")
    with zipfile.ZipFile(path) as z:
        require(len(z.namelist()) == len(set(z.namelist())) and z.testzip() is None, "archive integrity")
        return reconcile(lambda n: z.read(n).decode(), source, digest)


class Checks(unittest.TestCase):
    def fixture(self):
        source,apk = "a"*40,"b"*64
        data = {"installed-apk.sha256":apk+" installed.apk",
                "packaging.json":json.dumps(dict(source=source,packages=[dict(target="phone",abi="x86_64",apk_sha256=apk)])),
                "previous-resource.json":json.dumps(dict(source=source,installed_file_digest_verified=True))}
        samples,cycles = [],[]
        for i,phase in enumerate(["idle"]+["playing","close_3s","close_15s"]*5):
            f=["S"]+["0"]*21
            for k,v in ((11,i),(12,i),(19,99),(21,100+i)): f[k]=str(v)
            raw="7 (fixture) "+" ".join(f)
            mem=f"** MEMINFO in pid 7 [{PACKAGE}] **\nNative Heap 1 2 3 4 5 6 7 8\nDalvik Heap 1 2 3 4 5 6 8 9\nTOTAL PSS: {200+i}\nViews: 10\nActivities: 1\n"
            data[f"retention-{i:02d}-stat.txt"]=raw
            data[f"retention-{i:02d}-meminfo.txt"]=mem
            samples.append(dict(raw_stat(raw),phase=phase,monotonic_ns=i+1,stat_probe_ns=1,
                                pss_kib=200+i,rss_kib=(100+i)*4,native_alloc_kib=7,dalvik_alloc_kib=8,views=10,activities=1))
        for i in range(5):
            cycles.append(dict(index=i+1,profile_id="p",media_identity="c"*64,previous_position_ms=i*4000,
                               playing_position_ms=i*4000+3000,closed_position_ms=(i+1)*4000))
        trend={}
        for k in METRICS:
            late=[s[k] for s in samples[3::3]]
            trend[k]=dict(idle=samples[0][k],after_close_15s=late,last_minus_first_close=late[-1]-late[0],
                          last_minus_idle=late[-1]-samples[0][k])
        data["resource-retention.txt"]="\n".join([f"Observed completed cycle {c['index']} position {c['closed_position_ms']}" for c in cycles]+[MARKER])
        data["resource-retention.json"]=json.dumps(dict(schema_version=1,source=source,platform="API35 x86_64 emulator",
            apk_sha256=apk,installed_file_digest_verified=True,prior_baseline_run=51982198607,fixture_sha256="d"*64,
            clock_ticks_per_second=100,page_size=4096,samples=samples,cycles=cycles,retention=trend))
        return source,data

    def test_valid(self):
        source,data=self.fixture()
        self.assertEqual(reconcile(data.__getitem__,source,"e"*64)["retention"]["pss_kib"]["last_minus_idle"],15)

    def test_raw_mismatch_and_log(self):
        for k,v in (("retention-01-meminfo.txt","bad"),("resource-retention.txt",""),("installed-apk.sha256","0"*64)):
            source,data=self.fixture();data[k]=v
            with self.assertRaises(ValueError):reconcile(data.__getitem__,source,"e"*64)

    def test_changed_trend_progress_and_process(self):
        for kind in ("trend","progress","process"):
            source,data=self.fixture();r=json.loads(data["resource-retention.json"])
            if kind=="trend":r["retention"]["pss_kib"]["last_minus_idle"]=999
            if kind=="progress":r["cycles"][2]["playing_position_ms"]=0
            if kind=="process":r["samples"][2]["pid"]=8
            data["resource-retention.json"]=json.dumps(r)
            with self.assertRaises(ValueError):reconcile(data.__getitem__,source,"e"*64)


if __name__ == "__main__":
    if sys.argv[1:]==["--self-test"]:
        unittest.main(argv=[sys.argv[0]],verbosity=2)
    elif len(sys.argv)==4:
        print(json.dumps(verify(Path(sys.argv[1]),sys.argv[2],sys.argv[3]),indent=2))
    else:
        raise SystemExit("Expected evidence ZIP, expected SHA256 and source SHA, or --self-test")
