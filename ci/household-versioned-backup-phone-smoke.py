"""Versioned portable backup via the actual Android document picker.

Run only after the integrated debug phone APK has been verified on the
dedicated disposable CI emulator. Reuse the historical picker scenario,
but add a real local viewing record and inspect the raw exported version.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import subprocess
import xml.etree.ElementTree as ET

PACKAGE = "com.decopa.erkvision.debug"
FILE = "erkvision-backup-runtime-fixture.mp4"
BACKUP = "/sdcard/Download/erkvision-household.json"


def check_export(raw, expected):
    data = json.loads(raw)
    # A normalized comparison alone would conceal an omitted version.
    assert type(data.get("schemaVersion")) is int and data["schemaVersion"] == 1
    assert data.get("profiles") and all(not p.get("pin") for p in data["profiles"])
    assert len(data.get("viewing", [])) == 1
    record = data["viewing"][0]
    assert record["media"]["provider"] == "local-document"
    assert record["profileId"] == expected["activeId"]
    assert record.get("favorite") is True and record["positionMs"] >= 3000
    assert record.get("displayTitle") == FILE
    assert not record.get("reopenAllowed", False)
    assert not record["media"].get("edition", "")
    assert len(record["media"]["item"]) == 64
    return data


def self_test():
    record = {"profileId":"one","media":{"provider":"local-document","item":"a"*64},
              "favorite":True,"positionMs":3000,"displayTitle":FILE}
    data = {"schemaVersion":1,"profiles":[{"id":"one","name":"One"}],
            "activeId":"one","viewing":[record]}
    assert check_export(json.dumps(data),data)==data
    for bad in ({k:v for k,v in data.items() if k!="schemaVersion"},
                dict(data,schemaVersion=True),dict(data,schemaVersion=2),
                dict(data,viewing=[dict(record,reopenAllowed=True)]),
                dict(data,viewing=[dict(record,profileId="other")])):
        try:
            check_export(json.dumps(bad),data)
        except AssertionError:
            pass
        else:
            raise AssertionError("Invalid portable backup accepted")
    print("PASS exact versioned portable backup guard",flush=True)


def run(helper, geometry, video, report):
    h = runpy.run_path(str(helper))
    g = runpy.run_path(str(geometry))
    assert h["PACKAGE"] == PACKAGE and g["PACKAGE"] == PACKAGE
    assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    adb,tree,until,snapshot=(h[k] for k in ("adb","tree","until","snapshot"))
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip()=="35"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip()=="x86_64"
    assert adb("shell","pm","path",PACKAGE).stdout.startswith("package:")
    assert video.is_file()
    report.parent.mkdir(parents=True,exist_ok=True)

    def capture(name):
        root=until(tree,"owned backup hierarchy "+name)
        assert any(n.get("package")==PACKAGE for n in root.iter("node"))
        report.with_name(name+".xml").write_bytes(ET.tostring(root,encoding="utf-8"))
        png=subprocess.run(["adb","exec-out","screencap","-p"],check=True,capture_output=True,timeout=25).stdout
        assert png.startswith(b"\x89PNG\r\n\x1a\n")
        report.with_name(name+".png").write_bytes(png)

    initial=h["fresh_two_profiles"]()
    assert len(initial["profiles"])==2 and not initial.get("viewing")
    active=initial["activeId"]
    remote="/sdcard/Download/"+FILE
    adb("shell","mkdir","-p","/sdcard/Download")
    adb("push",str(video),remote,timeout=60)
    adb("shell","am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+remote,check=False)
    h["choose_video"](FILE)
    until(lambda:h["own_visible_text"](tree(),"İlk görüntü alındı · Video boyutu: 640 × 360"),"real backup fixture first frame",seconds=45)
    until(lambda:(v if (v:=h["local_record"](active)) and v.get("positionMs",0)>=3000 else None),"real backup checkpoint",seconds=55)
    for label in ("Favorilere ekle","Kapat ve konumu kaydet"):
        pos=until(lambda:g["owned_target"](tree(),label),"exact visible owned "+label,seconds=30)
        adb("shell","input","tap",str(pos[0]),str(pos[1]))
        if label=="Favorilere ekle":
            until(lambda:h["own_visible_text"](tree(),"Favorilerden çıkar"),"favorite stored")
    original=h["expect_state"](lambda s:len(s.get("viewing",[]))==1 and s["viewing"][0].get("favorite") is True,"backup source record")
    assert original["profiles"]==initial["profiles"] and original["activeId"]==active
    expected=h["backup_expected"](original)
    capture("before-export")
    # This established scenario checks actual export, nonempty restore denial,
    # malformed import rejection, real picker restore and restart persistence.
    # Its only reset targets the verified disposable debug app.
    h["run_household_backup"]()
    restored=snapshot()
    assert h["normalize_backup"](restored)==expected
    raw=subprocess.run(["adb","exec-out","cat",BACKUP],check=True,capture_output=True,timeout=25).stdout
    exported=check_export(raw,expected)
    assert h["normalize_backup"](exported)==expected
    assert restored["activeId"]==active and len(restored["profiles"])==2
    capture("restored-restart")
    report.with_name("portable-export.json").write_bytes(raw)
    report.write_text(json.dumps({"schemaVersion":1,"profiles":2,"real_records":1,
        "portable_equal":True,"restart_preserved":True,"no_reopen_grant":True,
        "export_sha256":hashlib.sha256(raw).hexdigest()},indent=2)+"\n")
    print("PASS actual versioned backup with local viewing metadata and restart",flush=True)


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--helper",type=Path)
    p.add_argument("--geometry",type=Path)
    p.add_argument("--video",type=Path)
    p.add_argument("--report",type=Path)
    a=p.parse_args()
    if a.self_test: self_test()
    else:
        assert a.helper and a.geometry and a.video and a.report
        run(a.helper,a.geometry,a.video,a.report)
