"""Bounded synthetic phone resource baseline; never a physical or optimization claim."""
import json
import os
import re
import runpy
import sys
import time
import unittest
from pathlib import Path

def parse_stat(raw):
    # comm may contain whitespace or closing parentheses. Fields after the last ')'
    # start at Linux proc stat field 3 (state); utime/stime are fields 14/15.
    start, end = raw.find("("), raw.rfind(")")
    assert 0 < start < end
    pid = int(raw[:start].strip())
    fields = raw[end+1:].split()
    assert len(fields) >= 22
    user, kernel, birth, rss = (int(fields[i]) for i in (11,12,19,21))
    assert pid > 0 and min(user,kernel,birth,rss) >= 0
    return {"pid":pid,"start_ticks":birth,"user_ticks":user,"kernel_ticks":kernel,"rss_pages":rss}

def parse_meminfo(raw):
    # App Summary from dumpsys meminfo PID. Require exactly one numeric TOTAL PSS.
    values = re.findall(r"(?m)^\s*TOTAL PSS:\s*(\d+)\b",raw)
    assert len(values)==1,("missing or ambiguous TOTAL PSS",values)
    return int(values[0])

def interval_cpu(a,b,hz):
    assert hz>0 and a["pid"]==b["pid"] and a["start_ticks"]==b["start_ticks"]
    elapsed=b["monotonic_ns"]-a["monotonic_ns"]
    du=b["user_ticks"]-a["user_ticks"]
    ds=b["kernel_ticks"]-a["kernel_ticks"]
    assert elapsed>0 and du>=0 and ds>=0
    return (du+ds)*100.0*1_000_000_000/(hz*elapsed)

def run(fixture,output):
    assert os.environ.get("CI")=="true" and os.environ.get("ANDROID_SERIAL")=="emulator-5554"
    h=runpy.run_path(str(Path(__file__).with_name("translation-player-runtime.py")))
    adb,until,tap=(h[n] for n in ("adb","until","tap_own"))
    package=h["PACKAGE"]
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip()=="35"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip()=="x86_64"
    hz=int(adb("shell","getconf","CLK_TCK").stdout.strip())
    page=int(adb("shell","getconf","PAGE_SIZE").stdout.strip())
    assert hz>0 and page>0
    h["h"]["fresh_two_profiles"]()
    remote="/sdcard/Download/"+fixture.name
    adb("push",str(fixture),remote,timeout=60)
    h["zip_ui"]["exact_fixture_digest"](fixture,remote)
    adb("shell","am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+remote,check=False)
    pid=int(adb("shell","pidof",package).stdout.strip())
    def sample(phase):
        assert adb("shell","pidof",package).stdout.strip()==str(pid)
        # run-as is permitted only for this disposable debug package; no root.
        before=time.monotonic_ns()
        raw=adb("shell","run-as",package,"cat","/proc/"+str(pid)+"/stat").stdout
        after=time.monotonic_ns()
        stat=parse_stat(raw)
        assert stat["pid"]==pid
        mem=adb("shell","dumpsys","meminfo",str(pid),timeout=30).stdout
        stat.update(phase=phase,monotonic_ns=(before+after)//2,
                    stat_probe_ns=after-before,pss_kib=parse_meminfo(mem),
                    rss_kib=stat["rss_pages"]*page//1024)
        return stat,raw,mem
    result={"schema_version":1,"fixture_sha256":__import__("hashlib").sha256(fixture.read_bytes()).hexdigest(),
            "platform":"API35 x86_64 emulator","clock_ticks_per_second":hz,"page_size":page,
            "samples":[],"limits":"Synthetic debug process only; CPU percent of one core, PSS/RSS snapshots, host monotonic UI timing includes picker interaction and UI polling. Not decoded frame counters, thermal, physical-device or improvement evidence."}
    output.parent.mkdir(parents=True,exist_ok=True)
    def capture(phase):
        stat,raw,mem=sample(phase)
        n=len(result["samples"])
        result["samples"].append(stat)
        (output.parent/f"resource-{n:02d}-stat.txt").write_text(raw)
        (output.parent/f"resource-{n:02d}-meminfo.txt").write_text(mem)
        output.write_text(json.dumps(result,indent=2)+"\n")
    capture("idle")
    start=time.monotonic_ns()
    tap("Video dosyası aç")
    h["zip_ui"]["select_downloads_document"](fixture.name)
    until(lambda:h["own_label"]("İlk görüntü alındı · Video boyutu: 640 × 360"),"first-frame UI state",seconds=45)
    result["picker_to_first_frame_ui_ms"]=(time.monotonic_ns()-start)//1_000_000
    for _ in range(4):
        capture("playing")
        time.sleep(3)
    tap("Kapat ve konumu kaydet")
    until(lambda:h["visible"]("Aile profilleri"),"normal player exit")
    time.sleep(3)
    capture("after_close")
    samples=result["samples"]
    assert len(samples)==6
    assert len({(a["pid"],a["start_ticks"]) for a in samples})==1
    result["playing_interval_cpu_percent_one_core"]=[interval_cpu(a,b,hz) for a,b in zip(samples[1:4],samples[2:5])]
    output.write_text(json.dumps(result,indent=2)+"\n")
    print("PASS bounded synthetic phone resource samples and CPU intervals",flush=True)

class Checks(unittest.TestCase):
    def test_stat_comm_and_fields(self):
        fields=["S"]+["0"]*21
        for i,n in ((11,30),(12,5),(19,123),(21,42)):fields[i]=str(n)
        self.assertEqual(parse_stat("7 (name ) with space) "+" ".join(fields)),
            {"pid":7,"start_ticks":123,"user_ticks":30,"kernel_ticks":5,"rss_pages":42})
        with self.assertRaises(AssertionError):parse_stat("7 (bad) S")
    def test_meminfo(self):
        self.assertEqual(parse_meminfo("  TOTAL PSS:  23456   TOTAL RSS: 100000\n"),23456)
        for raw in ("TOTAL RSS: 40","TOTAL PSS: N/A","TOTAL PSS: 3\nTOTAL PSS: 4"):
            with self.assertRaises(AssertionError):parse_meminfo(raw)
    def test_cpu_identity_and_monotonicity(self):
        a={"pid":7,"start_ticks":99,"user_ticks":10,"kernel_ticks":5,"monotonic_ns":1_000_000_000}
        b={**a,"user_ticks":85,"kernel_ticks":30,"monotonic_ns":2_000_000_000}
        self.assertEqual(interval_cpu(a,b,100),100.0)
        for invalid in ({**b,"pid":8},{**b,"start_ticks":100},{**b,"user_ticks":9},{**b,"monotonic_ns":a["monotonic_ns"]}):
            with self.assertRaises(AssertionError):interval_cpu(a,invalid,100)

if __name__=="__main__":
    if sys.argv[1:]==["--self-test"]:unittest.main(argv=[sys.argv[0]],verbosity=2)
    elif len(sys.argv)==3:run(Path(sys.argv[1]),Path(sys.argv[2]))
    else:raise SystemExit("Expected synthetic video and evidence JSON path, or --self-test")
