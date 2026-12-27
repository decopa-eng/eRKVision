"""Exercise actual local launch views, restart and locked profile boundary.
Fresh API35 x86_64 debug emulator only, synthetic media, read-only snapshots.
"""
import argparse
import copy
import json
import os
import re
import time
from pathlib import Path
import runpy
import subprocess
import xml.etree.ElementTree as ET

PACKAGE = "com.decopa.erkvision.debug"
NAMES = ("LaunchOne", "LaunchTwo")
FILES = ("erkvision-launch-favorite.mp4", "erkvision-launch-progress.mp4")
RETURN = "Ana merkeze dön"
LOCKED = "Bu profil kilitli. İzleme kayıtlarını açmak için PIN girin."


def bounds(node):
    m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    return tuple(map(int, m.groups())) if m else None


def owned_target(root, label):
    # Fixed synthetic API35 viewport from the workflow (1080x1920, density 240).
    # One-pixel clipped label at [54,1871][292,1872] was reported visible,
    # but the tap could not open the preference dialog in run 52093307749.
    if root is None:
        return None
    parents = {child: parent for parent in root.iter() for child in parent}
    matches = set()
    for n in root.iter("node"):
        if n.get("package") != PACKAGE or n.get("text") != label:
            continue
        b = bounds(n)
        if not b or not (0 <= b[0] < b[2] <= 1080 and 36 <= b[1] < b[3] <= 1872 and b[2]-b[0] >= 8 and b[3]-b[1] >= 18):
            continue
        current = n
        while current is not None and current.get("package") == PACKAGE and current.get("enabled") == "true":
            if current.get("clickable") == "true":
                box = bounds(current)
                if box:
                    x1,y1,x2,y2 = box
                    x,y = (x1+x2)//2,(y1+y2)//2
                    if (0 <= x1 < x2 <= 1080 and 36 <= y1 < y2 <= 1872
                            and x2-x1 >= 36 and y2-y1 >= 36 and 54 <= y <= 1854
                            and x1 <= b[0] <= b[2] <= x2 and y1 <= b[1] <= b[3] <= y2):
                        matches.add((x,y))
                break
            current = parents.get(current)
    return next(iter(matches)) if len(matches) == 1 else None


def selected_filter(root, label):
    if root is None:
        return False
    parents = {child: parent for parent in root.iter() for child in parent}
    matches = 0
    for n in root.iter("node"):
        if n.get("package") != PACKAGE or n.get("text") != label:
            continue
        current = n
        while current is not None and current.get("package") == PACKAGE:
            if current.get("enabled") == "false":
                matches += 1
                break
            current = parents.get(current)
    return matches == 1


def expected_preference(before, name, value):
    after = copy.deepcopy(before)
    profile = next(p for p in after["profiles"] if p["name"] == name)
    if value == "HUB":
        profile.get("presentation", {}).pop("launchScreen", None)
        if not profile.get("presentation"):
            profile.pop("presentation", None)
    else:
        profile.setdefault("presentation", {})["launchScreen"] = value
    return after


def self_test():
    root = ET.fromstring('<hierarchy><node package="'+PACKAGE+'" text="Favoriler" enabled="true"/><node package="'+PACKAGE+'" enabled="false"><node package="'+PACKAGE+'" text="Favoriler" enabled="true"/></node></hierarchy>')
    assert selected_filter(root,"Favoriler")
    root[1].set("enabled","true")
    assert not selected_filter(root,"Favoriler")
    root[1].set("enabled","false")
    root[1][0].set("package","foreign")
    assert not selected_filter(root,"Favoriler")
    old={"profiles":[{"name":"A","presentation":{"theme":"PLATINUM"}},{"name":"B"}],"viewing":[{"x":1}]}
    new=expected_preference(old,"A","FAVORITES")
    assert new["profiles"][0]["presentation"]=={"theme":"PLATINUM","launchScreen":"FAVORITES"}
    assert new["profiles"][1]==old["profiles"][1] and new["viewing"]==old["viewing"]
    assert expected_preference(new,"A","HUB")==old
    target = ET.fromstring('<hierarchy><node package="'+PACKAGE+'" enabled="true" clickable="true" bounds="[36,1844][310,1872]"><node package="'+PACKAGE+'" text="Açılış ekranı: Ana merkez" enabled="true" bounds="[54,1871][292,1872]"/></node></hierarchy>')
    label = "Açılış ekranı: Ana merkez"
    assert owned_target(target,label) is None
    target[0].set("bounds","[36,800][310,872]")
    target[0][0].set("bounds","[54,821][292,851]")
    assert owned_target(target,label)==(173,836)
    target[0][0].set("package","foreign")
    assert owned_target(target,label) is None
    target[0][0].set("package",PACKAGE)
    target[0].set("enabled","false")
    assert owned_target(target,label) is None
    target[0].set("enabled","true")
    duplicate=copy.deepcopy(target[0])
    duplicate.set("bounds","[36,900][310,972]")
    duplicate[0].set("bounds","[54,921][292,951]")
    target.append(duplicate)
    assert owned_target(target,label) is None
    print("PASS launch filter ownership, clipped tap and isolated preference self-test",flush=True)


def scenario(helper, video, report):
    h=runpy.run_path(str(helper))
    assert h["PACKAGE"]==PACKAGE and os.environ.get("CI")=="true"
    assert os.environ.get("ANDROID_SERIAL")=="emulator-5554"
    adb,tree,until,tap,snapshot=(h[k] for k in ("adb","tree","until","tap","snapshot"))
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip()=="35"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip()=="x86_64"
    assert video.is_file()
    h["launch"]()
    initial=snapshot()
    assert initial is None or not initial.get("profiles") and not initial.get("viewing")
    phases=[]
    def own(label,root=None):
        return h["own_visible_text"](tree() if root is None else root,label)
    def show(label):
        h["reveal_household_text"](label,"owned "+label)
    def click(label,scroll=True):
        def locate():
            return owned_target(tree(),label)
        if scroll:
            # Inspect a fresh hierarchy after every bounded gesture; do not
            # delegate to the historical helper's first matching clipped node.
            for direction in ("down","up"):
                for _ in range(7):
                    pos=locate()
                    if pos:
                        adb("shell","input","tap",str(pos[0]),str(pos[1]))
                        return
                    start,end=("1510","530") if direction=="down" else ("530","1510")
                    adb("shell","input","swipe","540",start,"540",end,"400")
                    time.sleep(.6)
        pos=until(locate,"fully visible owned clickable "+label,seconds=35)
        adb("shell","input","tap",str(pos[0]),str(pos[1]))
    def capture(phase):
        root=until(tree,"synthetic "+phase+" hierarchy")
        report.with_name(phase+".xml").write_bytes(ET.tostring(root,encoding="utf-8"))
        shot=subprocess.run(["adb","exec-out","screencap","-p"],check=True,capture_output=True,timeout=25).stdout
        assert shot.startswith(b"\x89PNG\r\n\x1a\n")
        report.with_name(phase+".png").write_bytes(shot)
        phases.append(phase)
        print("PASS actual launch view "+phase,flush=True)
    def restart(expected):
        adb("shell","am","force-stop",PACKAGE)
        h["launch"]()
        h["expect_state"](lambda s:s==expected,"exact state after restart")
    def hub(name):
        show("Seçili: "+name)
        show("Video dosyası aç")
        assert not own(RETURN)
    def select(name):
        click(name)
        h["expect_state"](lambda s:s["activeId"]==ids[name],"selected "+name)
    def set_preference(name,old,choice,value):
        before=snapshot()
        click("Açılış ekranı: "+old)
        until(lambda: own("Açılış ekranı") and own(choice),"opened launch preference dialog")
        click(choice,False)
        wanted=expected_preference(before,name,value)
        h["expect_state"](lambda s:s==wanted,"exact preference-only mutation")
        hub(name)
        return wanted
    def landing(filter_label,filename,other,phase):
        show(RETURN)
        show(filter_label)
        until(lambda:selected_filter(tree(),filter_label),"actual selected filter "+filter_label)
        show(filename)
        root=until(tree,"owned record hierarchy")
        assert own(filename,root) and not own(other,root)
        assert not own("Kapat ve konumu kaydet",root)
        capture(phase)

    for i,name in enumerate(NAMES):
        for _ in range(6):
            root=tree()
            if root is not None and any(n.get("package")==PACKAGE and n.get("class")=="android.widget.EditText" and n.get("enabled")=="true" and h["center"](n.get("bounds","")) for n in root.iter("node")):
                break
            adb("shell","input","swipe","540","530","540","1510","400")
        h["enter_profile_name"](name)
        click("Profil ekle")
        h["expect_state"](lambda s:h["names"](s)==set(NAMES[:i+1]),"create "+name)
    ids={p["name"]:p["id"] for p in snapshot()["profiles"]}
    assert len(set(ids.values()))==2
    for i,(name,filename) in enumerate(zip(NAMES,FILES)):
        if i: select(name)
        hub(name)
        remote="/sdcard/Download/"+filename
        adb("shell","mkdir","-p","/sdcard/Download")
        adb("push",str(video),remote,timeout=60)
        adb("shell","am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+remote,check=False)
        h["choose_video"](filename)
        until(lambda:own("İlk görüntü alındı · Video boyutu: 640 × 360"),"real first frame")
        until(lambda:(v if (v:=h["local_record"](ids[name])) and v.get("positionMs",0)>=3000 else None),"advancing checkpoint",55)
        if i==0:
            click("Favorilere ekle",False)
            until(lambda:own("Favorilerden çıkar"),"favorite state")
        click("Kapat ve konumu kaydet",False)
        hub(name)
        v=h["local_record"](ids[name])
        assert v["displayTitle"]==filename and v.get("favorite",False)==(i==0)
        assert 3000<=v["positionMs"]<180000 and not v.get("watched",False)
    before=snapshot()
    assert len(before["viewing"])==2
    assert len({v["media"]["item"] for v in before["viewing"]})==2
    state=set_preference(NAMES[1],"Ana merkez","Kaldığın yerden devam","CONTINUE_WATCHING")
    select(NAMES[0])
    state=set_preference(NAMES[0],"Ana merkez","Favoriler","FAVORITES")
    select(NAMES[1])
    landing("İzlemeye devam et",FILES[1],FILES[0],"other-progress")
    click(RETURN)
    hub(NAMES[1])
    select(NAMES[0])
    landing("Favoriler",FILES[0],FILES[1],"first-favorites")
    state=snapshot()
    restart(state)
    landing("Favoriler",FILES[0],FILES[1],"restart-favorites")
    # Back on this verified landing must return to the hub, not exit.
    show(RETURN)
    adb("shell","input","keyevent","4")
    hub(NAMES[0])
    capture("back-to-hub")
    assert snapshot()==state
    click("PIN ayarla veya değiştir")
    h["enter_synthetic_pin"](["123456","123456"])
    protected=h["expect_state"](lambda s:any(p["id"]==ids[NAMES[0]] and p.get("pin") for p in s["profiles"]),"synthetic protected profile")
    assert protected["viewing"]==state["viewing"]
    assert protected["profiles"][1]==state["profiles"][1]
    restart(protected)
    show(LOCKED)
    root=until(tree,"locked hub")
    assert not own(RETURN,root) and not own(FILES[0],root)
    assert not selected_filter(root,"Favoriler")
    capture("locked-restart")
    click("Profil kilidini aç")
    h["enter_synthetic_pin"](["123456"])
    landing("Favoriler",FILES[0],FILES[1],"unlocked-favorites")
    assert snapshot()==protected
    report.write_text(json.dumps({"phases":phases,"profiles":2,"real_records":2,
        "preferences_isolated":True,"restart_preserved":True,"locked_landing_hidden":True,
        "unlock_restores_landing":True,"back_returns_hub":True},indent=2)+"\n")


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--helper",type=Path)
    p.add_argument("--video",type=Path)
    p.add_argument("--report",type=Path)
    a=p.parse_args()
    if a.self_test:
        self_test()
    else:
        assert a.helper and a.video and a.report
        scenario(a.helper,a.video,a.report)


if __name__=="__main__":
    main()
