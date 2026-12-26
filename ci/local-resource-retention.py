"""Repeated synthetic local playback in one debug process. Descriptive data, not leak proof."""
import hashlib
import json
import os
import re
import runpy
import sys
import time
import unittest
from pathlib import Path

def heap_alloc(raw, name):
    matches=re.findall(r"(?m)^\s*"+re.escape(name)+r"\s+((?:\d+\s+){7}\d+)\s*$",raw)
    assert len(matches)==1,(name,matches)
    return int(matches[0].split()[6])

def object_count(raw, name):
    matches=re.findall(r"\b"+re.escape(name)+r":\s*(\d+)\b",raw)
    assert len(matches)==1,(name,matches)
    return int(matches[0])

def describe(samples, cycles):
    assert len(samples)==16 and len(cycles)==5
    assert len({(x["pid"],x["start_ticks"]) for x in samples})==1
    assert [x["phase"] for x in samples]==["idle"]+["playing","close_3s","close_15s"]*5
    assert all(b["monotonic_ns"]>a["monotonic_ns"] and
               b["user_ticks"]>=a["user_ticks"] and b["kernel_ticks"]>=a["kernel_ticks"]
               for a,b in zip(samples,samples[1:]))
    assert all(c["index"]==i+1 and c["playing_position_ms"]>=c["previous_position_ms"]+3000
               and c["closed_position_ms"]>=c["playing_position_ms"]
               for i,c in enumerate(cycles))
    assert all(b["previous_position_ms"]==a["closed_position_ms"] for a,b in zip(cycles,cycles[1:]))
    assert len({(c["profile_id"],c["media_identity"]) for c in cycles})==1
    late=samples[3::3]
    return {key:{"idle":samples[0][key],"after_close_15s":[x[key] for x in late],
                 "last_minus_first_close":late[-1][key]-late[0][key],
                 "last_minus_idle":late[-1][key]-samples[0][key]}
            for key in ("pss_kib","rss_kib","native_alloc_kib","dalvik_alloc_kib","views","activities")}

def run(fixture,output):
    assert os.environ.get("CI")=="true" and os.environ.get("ANDROID_SERIAL")=="emulator-5554"
    b=runpy.run_path(str(Path(__file__).with_name("local-resource-baseline.py")))
    h=runpy.run_path(str(Path(__file__).with_name("translation-player-runtime.py")))
    adb,until,tap=(h[n] for n in ("adb","until","tap_own"))
    package=h["PACKAGE"]
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip()=="35"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip()=="x86_64"
    page=int(adb("shell","getconf","PAGE_SIZE").stdout.strip())
    hz=int(adb("shell","getconf","CLK_TCK").stdout.strip())
    assert page>0 and hz>0
    initial=h["h"]["fresh_two_profiles"]()
    assert not initial.get("viewing")
    profiles={x["id"] for x in initial["profiles"]}
    remote="/sdcard/Download/"+fixture.name
    adb("push",str(fixture),remote,timeout=60)
    h["zip_ui"]["exact_fixture_digest"](fixture,remote)
    adb("shell","am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+remote,check=False)
    pid=int(adb("shell","pidof",package).stdout.strip())
    result={"schema_version":1,"platform":"API35 x86_64 emulator","fixture_sha256":hashlib.sha256(fixture.read_bytes()).hexdigest(),
            "clock_ticks_per_second":hz,"page_size":page,"samples":[],"cycles":[],
            "limits":"Same-source rebuilt debug APK; one process, five synthetic sessions. Persisted positions demonstrate playback progress, not decoded-frame counts. No forced GC, no leak threshold or physical/optimization claim."}
    output.parent.mkdir(parents=True,exist_ok=True)
    def save():
        output.write_text(json.dumps(result,indent=2)+"\n")
    def record():
        state=h["h"]["snapshot"]()
        if state is None:return None
        rows=[v for v in state.get("viewing",[]) if v["media"]["provider"]=="local-document"]
        assert len(rows)<=1,"unexpected local records"
        if not rows:return None
        row=rows[0]
        assert row["profileId"] in profiles and row.get("displayTitle")==fixture.name
        assert not row.get("watched",False),"fixture exhausted"
        return row
    def capture(phase):
        assert adb("shell","pidof",package).stdout.strip()==str(pid)
        before=time.monotonic_ns()
        raw=adb("shell","run-as",package,"cat","/proc/"+str(pid)+"/stat").stdout
        after=time.monotonic_ns()
        stat=b["parse_stat"](raw)
        assert stat["pid"]==pid
        mem=adb("shell","dumpsys","meminfo",str(pid),timeout=30).stdout
        assert re.search(r"(?m)^\*\* MEMINFO in pid "+str(pid)+r" \["+re.escape(package)+r"\] \*\*$",mem)
        stat.update(phase=phase,monotonic_ns=(before+after)//2,stat_probe_ns=after-before,
                    pss_kib=b["parse_meminfo"](mem),rss_kib=stat["rss_pages"]*page//1024,
                    native_alloc_kib=heap_alloc(mem,"Native Heap"),dalvik_alloc_kib=heap_alloc(mem,"Dalvik Heap"),
                    views=object_count(mem,"Views"),activities=object_count(mem,"Activities"))
        if result["samples"]:
            assert stat["start_ticks"]==result["samples"][0]["start_ticks"]
        n=len(result["samples"])
        (output.parent/f"retention-{n:02d}-stat.txt").write_text(raw)
        (output.parent/f"retention-{n:02d}-meminfo.txt").write_text(mem)
        result["samples"].append(stat);save()
    capture("idle")
    previous=0
    for index in range(1,6):
        tap("Video dosyası aç")
        h["zip_ui"]["select_downloads_document"](fixture.name)
        until(lambda:h["own_label"]("İlk görüntü alındı · Video boyutu: 640 × 360"),"first-frame label",seconds=45)
        def progress():
            r=record()
            return r if r and r["positionMs"]>=previous+3000 else None
        playing=until(progress,"advancing persisted local playback position",seconds=35)
        capture("playing")
        tap("Kapat ve konumu kaydet")
        until(lambda:h["own_label"]("Aile profilleri"),"normal close")
        def final_record():
            r=record()
            return r if r and r["positionMs"]>=playing["positionMs"] else None
        closed=until(final_record,"final persisted position")
        assert closed["profileId"]==playing["profileId"] and closed["media"]==playing["media"]
        assert h["zip_ui"]["side_root_empty"](),"unexpected subtitle workspace"
        closed_ns=time.monotonic_ns()
        time.sleep(3)
        capture("close_3s")
        time.sleep(max(0,15-(time.monotonic_ns()-closed_ns)/1e9))
        capture("close_15s")
        result["cycles"].append(dict(index=index,profile_id=closed["profileId"],
            media_identity=hashlib.sha256(json.dumps(closed["media"],sort_keys=True).encode()).hexdigest(),
            previous_position_ms=previous,playing_position_ms=playing["positionMs"],closed_position_ms=closed["positionMs"]))
        previous=closed["positionMs"];save()
        print("Observed completed cycle",index,"position",previous,flush=True)
    result["retention"]=describe(result["samples"],result["cycles"]);save()
    print("PASS five successive local sessions with advancing positions and resource samples",flush=True)

class Checks(unittest.TestCase):
    def test_heap_and_objects(self):
        raw="  Native Heap 1 2 3 4 5 6 7 8\n Views: 15 ViewRootImpl: 1\n Activities: 1\n"
        self.assertEqual(heap_alloc(raw,"Native Heap"),7)
        self.assertEqual(object_count(raw,"Views"),15)
        self.assertEqual(object_count(raw,"Activities"),1)
        with self.assertRaises(AssertionError):heap_alloc(raw+raw,"Native Heap")
        with self.assertRaises(AssertionError):object_count(raw+raw,"Views")
    def fixture(self):
        samples=[dict(phase=p,pid=1,start_ticks=2,monotonic_ns=i+1,user_ticks=i,kernel_ticks=i,
            pss_kib=100+i,rss_kib=200+i,native_alloc_kib=20,dalvik_alloc_kib=30,views=10,activities=1)
            for i,p in enumerate(["idle"]+["playing","close_3s","close_15s"]*5)]
        cycles=[dict(index=i+1,profile_id="p",media_identity="m",previous_position_ms=i*4000,
            playing_position_ms=i*4000+3000,closed_position_ms=(i+1)*4000) for i in range(5)]
        return samples,cycles
    def test_descriptive_trend(self):
        s,c=self.fixture()
        self.assertEqual(describe(s,c)["pss_kib"],dict(idle=100,after_close_15s=[103,106,109,112,115],
            last_minus_first_close=12,last_minus_idle=15))
    def test_reject_process_phase_or_progress_changes(self):
        for target,key,value in (("sample","pid",2),("sample","phase","idle"),("sample","user_ticks",-1),
                                 ("cycle","playing_position_ms",1),("cycle","media_identity","other")):
            s,c=self.fixture()
            (s if target=="sample" else c)[2][key]=value
            with self.assertRaises(AssertionError):describe(s,c)

if __name__=="__main__":
    if sys.argv[1:]==["--self-test"]:unittest.main(argv=[sys.argv[0]],verbosity=2)
    elif len(sys.argv)==3:run(Path(sys.argv[1]),Path(sys.argv[2]))
    else:raise SystemExit("Expected synthetic video and evidence JSON path, or --self-test")
