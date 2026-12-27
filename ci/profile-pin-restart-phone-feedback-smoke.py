"""Actual process-restart PIN attempt persistence on an exclusive CI phone."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.decopa.erkvision.debug"
LOCKED = "Bu profil kilitli. İzleme kayıtlarını açmak için PIN girin."
ERROR = "Profil işlemi başarısız. Mevcut kayıtlar otomatik silinmedi."
INCORRECT = "PIN yanlış."
LIMITED = "PIN deneme sınırına ulaşıldı. Bekleme süresi dolduğunda tekrar deneyin."
UNLOCK = "Profil kilidini aç"
LOCK = "Profili kilitle"
DIRECTORY = "no_backup/household-pin-attempts"


def budget_name(profile_id):
    return hashlib.sha256(profile_id.encode("utf-8")).hexdigest() + ".count"


def self_test():
    assert len(budget_name("one")) == 70
    assert budget_name("../one") != budget_name("one")
    assert "/" not in budget_name("../one")
    print("PASS scoped synthetic PIN budget path", flush=True)


def scenario(helper, geometry, report):
    h = runpy.run_path(str(helper))
    g = runpy.run_path(str(geometry))
    assert h["PACKAGE"] == PACKAGE and g["PACKAGE"] == PACKAGE
    assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    adb, tree, until, snapshot = (h[k] for k in ("adb","tree","until","snapshot"))
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip() == "35"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip() == "x86_64"
    assert adb("shell","pm","path",PACKAGE).stdout.startswith("package:")
    phases = []
    rejections = []
    def own(label):
        root = tree()
        return root is not None and h["own_visible_text"](root,label)
    def click(label):
        for direction in ("down","up"):
            for _ in range(7):
                pos = g["owned_target"](tree(),label)
                if pos:
                    adb("shell","input","tap",str(pos[0]),str(pos[1]))
                    return
                start,end = ("1510","530") if direction == "down" else ("530","1510")
                adb("shell","input","swipe","540",start,"540",end,"400")
                time.sleep(.6)
        pos = until(lambda:g["owned_target"](tree(),label),"fully visible owned "+label,seconds=35)
        adb("shell","input","tap",str(pos[0]),str(pos[1]))
    def capture(phase, count):
        root = until(tree,"owned hierarchy "+phase)
        report.with_name(phase+".xml").write_bytes(ET.tostring(root,encoding="utf-8"))
        shot = subprocess.run(["adb","exec-out","screencap","-p"],check=True,capture_output=True,timeout=25).stdout
        assert shot.startswith(b"\x89PNG\r\n\x1a\n")
        report.with_name(phase+".png").write_bytes(shot)
        phases.append({"phase":phase,"count":count})
        print("PASS persistent PIN "+phase,flush=True)
    def budget(profile_id):
        filename = budget_name(profile_id)
        listing = adb("shell","run-as",PACKAGE,"ls","-A",DIRECTORY,check=False)
        if listing.returncode != 0:
            raise AssertionError("PIN budget directory not readable")
        if filename not in listing.stdout.splitlines():
            return 0
        raw = subprocess.run(["adb","exec-out","run-as",PACKAGE,"cat",DIRECTORY+"/"+filename],
                             check=True,capture_output=True,timeout=15).stdout
        assert len(raw)==1 and 1<=raw[0]<=5
        return raw[0]
    def unchanged():
        assert snapshot()==protected
    def restart():
        old = adb("shell","pidof",PACKAGE).stdout.strip()
        assert old.isdigit()
        adb("shell","am","force-stop",PACKAGE)
        until(lambda:not adb("shell","pidof",PACKAGE,check=False).stdout.strip(),"previous process stopped",seconds=20)
        h["launch"]()
        new = adb("shell","pidof",PACKAGE).stdout.strip()
        assert new.isdigit() and new!=old
        unchanged()
        h["reveal_household_text"](LOCKED,"locked after actual process restart")
    def attempt(pin, count):
        click(UNLOCK)
        h["enter_synthetic_pin"]([pin])
        until(lambda:own(ERROR),"rejected PIN result",seconds=30)
        reason = "limited" if pin == "123456" else "incorrect"
        message = LIMITED if reason == "limited" else INCORRECT
        opposite = INCORRECT if reason == "limited" else LIMITED
        h["reveal_household_text"](message,"actual localized PIN rejection")
        root = until(lambda: (r if h["own_visible_text"](r := tree(), message) else None),
                     "exact owned rejection text",seconds=25)
        assert not h["own_visible_text"](root,opposite)
        report.with_name("rejection-"+str(len(rejections)+1)+".xml").write_bytes(ET.tostring(root,encoding="utf-8"))
        rejections.append(reason)
        h["reveal_household_text"](LOCKED,"profile remains locked")
        assert budget(target)==count
        assert budget(other)==0
        unchanged()

    initial=h["fresh_two_profiles"]()
    assert len(initial["profiles"])==2 and not initial.get("viewing")
    target=initial["activeId"]
    other=next(p["id"] for p in initial["profiles"] if p["id"]!=target)
    click("PIN ayarla veya değiştir")
    h["enter_synthetic_pin"](["123456","123456"])
    protected=h["expect_state"](lambda s:any(p["id"]==target and p.get("pin") for p in s["profiles"]),"synthetic credential")
    assert protected["viewing"]==initial["viewing"] if "viewing" in initial else not protected.get("viewing")
    assert next(p for p in protected["profiles"] if p["id"]==other)==next(p for p in initial["profiles"] if p["id"]==other)
    click(LOCK)
    h["reveal_household_text"](LOCKED,"initial lock")
    for count in (1,2,3):
        attempt("000000",count)
    capture("three-wrong",3)
    restart()
    assert budget(target)==3
    capture("partial-restart",3)
    for count in (4,5):
        attempt("000000",count)
    capture("five-wrong",5)
    restart()
    assert budget(target)==5
    capture("blocked-restart",5)
    # The first verification request in the new process starts the
    # conservative monotonic cooldown. Correct PIN must still be denied.
    attempt("123456",5)
    capture("correct-denied",5)
    time.sleep(31)
    click(UNLOCK)
    h["enter_synthetic_pin"](["123456"])
    h["reveal_household_text"](LOCK,"correct PIN after bounded wait")
    until(lambda:budget(target)==0,"durable cleared budget",seconds=20)
    assert budget(other)==0
    unchanged()
    capture("correct-recovered",0)
    restart()
    assert budget(target)==0
    capture("cleared-restart",0)
    report.write_text(json.dumps({"phases":phases,"profiles":2,"restarts":3,
        "state_unchanged":True,"other_budget_unchanged":True,"rejections":rejections},indent=2)+"\n")


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--helper",type=Path)
    p.add_argument("--geometry",type=Path)
    p.add_argument("--report",type=Path)
    a=p.parse_args()
    if a.self_test:
        self_test()
    else:
        assert a.helper and a.geometry and a.report
        scenario(a.helper,a.geometry,a.report)


if __name__=="__main__":
    main()
