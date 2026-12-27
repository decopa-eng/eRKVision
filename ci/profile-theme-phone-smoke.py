"""Verify persisted local profile accent and actual rendered button pixels.

Dedicated API35 x86_64 debug emulator only; read-only profile snapshots.
No server, document picker, private-state writes or real user data.
"""
import argparse
import copy
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import xml.etree.ElementTree as ET

PACKAGE = "com.decopa.erkvision.debug"
COLORS = {"CHAMPAGNE": (216, 187, 131), "PLATINUM": (230, 228, 224)}
NAMES = ("ThemeOne", "ThemeTwo")


def button_bounds(root, label):
    if root is None:
        return None
    parents = {child: parent for parent in root.iter() for child in parent}
    matches = set()
    for node in root.iter("node"):
        if node.get("package") != PACKAGE or node.get("text") != label:
            continue
        current = node
        while current is not None and current.get("package") == PACKAGE and current.get("enabled") == "true":
            if current.get("clickable") == "true":
                m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", current.get("bounds", ""))
                if m:
                    x1, y1, x2, y2 = map(int, m.groups())
                    if x2-x1 >= 120 and y2-y1 >= 30:
                        matches.add((x1, y1, x2, y2))
                break
            current = parents.get(current)
    return next(iter(matches)) if len(matches) == 1 else None


def pixel_counts(raw):
    assert len(raw) and len(raw) % 3 == 0
    return {k: sum(raw[i:i+3] == bytes(v) for i in range(0, len(raw), 3)) for k,v in COLORS.items()}


def strip_theme(state):
    state = copy.deepcopy(state)
    for profile in state["profiles"]:
        p = profile.get("presentation", {})
        p.pop("theme", None)
        if not p:
            profile.pop("presentation", None)
    return state


def self_test():
    root = ET.fromstring('<hierarchy><node package="'+PACKAGE+'" enabled="true" clickable="true" bounds="[10,20][300,80]"><node package="'+PACKAGE+'" enabled="true" text="Seçili: ThemeOne"/></node></hierarchy>')
    assert button_bounds(root, "Seçili: ThemeOne") == (10,20,300,80)
    root[0][0].set("package","foreign")
    assert button_bounds(root, "Seçili: ThemeOne") is None
    assert pixel_counts(bytes(COLORS["PLATINUM"])*20 + bytes(COLORS["CHAMPAGNE"])*5)=={"CHAMPAGNE":5,"PLATINUM":20}
    assert strip_theme({"profiles":[{"id":"x","presentation":{"theme":"PLATINUM"}}]}) == {"profiles":[{"id":"x"}]}
    print("PASS theme bounds pixel and persistence self-test", flush=True)


def scenario(helper, report):
    h = runpy.run_path(str(helper))
    assert h["PACKAGE"] == PACKAGE and os.environ.get("CI") == "true"
    assert os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    adb, tree, until, tap, snapshot = (h[k] for k in ("adb","tree","until","tap","snapshot"))
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip()=="35"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip()=="x86_64"
    h["launch"]()
    initial = snapshot()
    assert initial is None or not initial.get("profiles") and not initial.get("viewing")

    for index,name in enumerate(NAMES):
        # With a small fresh household, the editor is reachable by scrolling.
        for _ in range(6):
            root=tree()
            if root is not None and any(n.get("package")==PACKAGE and n.get("class")=="android.widget.EditText" and n.get("enabled")=="true" and h["center"](n.get("bounds","")) for n in root.iter("node")):
                break
            adb("shell","input","swipe","540","530","540","1510","400")
        h["enter_profile_name"](name)
        tap("Profil ekle")
        h["expect_state"](lambda s: h["names"](s)==set(NAMES[:index+1]),"create "+name)
    before=snapshot()
    ids={p["name"]:p["id"] for p in before["profiles"]}
    assert len(set(ids.values()))==2 and before["activeId"]==ids[NAMES[0]]
    observations=[]

    def observe(name, theme, phase):
        label="Profil teması: "+("Şampanya" if theme=="CHAMPAGNE" else "Platin")
        h["reveal_household_text"](label,"visible theme "+theme)
        selected="Seçili: "+name
        h["reveal_household_text"](selected,"selected profile "+name)
        def capture():
            bounds=button_bounds(tree(),selected)
            if not bounds:
                return None
            x1,y1,x2,y2=bounds
            # Crop inside the filled Material button, not the brand header or
            # text elsewhere on screen. Whole button color must dominate.
            x,y,w,height=x1+12,y1+8,x2-x1-24,y2-y1-16
            png=subprocess.run(["adb","exec-out","screencap","-p"],check=True,capture_output=True,timeout=25).stdout
            raw=subprocess.run(["ffmpeg","-v","error","-f","image2pipe","-i","pipe:0","-vf",f"crop={w}:{height}:{x}:{y}","-frames:v","1","-f","rawvideo","-pix_fmt","rgb24","pipe:1"],input=png,capture_output=True,check=True,timeout=25).stdout
            counts=pixel_counts(raw)
            total=len(raw)//3
            if counts[theme] < total*0.45 or counts[theme] <= max(v for k,v in counts.items() if k!=theme):
                return None
            crop=report.with_name(phase+".png")
            subprocess.run(["ffmpeg","-v","error","-y","-f","rawvideo","-pixel_format","rgb24","-video_size",f"{w}x{height}","-i","pipe:0","-frames:v","1",str(crop)],input=raw,capture_output=True,check=True,timeout=25)
            return {"phase":phase,"profile":name,"theme":theme,"crop":crop.name,"width":w,"height":height,"pixels":total,"counts":counts}
        row=until(capture,"actual primary button pixels "+phase,seconds=45)
        observations.append(row)
        print("PASS rendered theme "+phase,flush=True)

    def select(name):
        tap(name)
        h["expect_state"](lambda s:s["activeId"]==ids[name],"select "+name)

    observe(NAMES[0],"CHAMPAGNE","default")
    tap("Profil teması: Şampanya")
    tap("Platin",scroll=False)
    chosen=h["expect_state"](lambda s: next(p for p in s["profiles"] if p["id"]==ids[NAMES[0]]).get("presentation",{}).get("theme")=="PLATINUM","persist alternate theme")
    assert strip_theme(chosen)==strip_theme(before)
    assert chosen["profiles"][1]==before["profiles"][1]
    observe(NAMES[0],"PLATINUM","changed")
    select(NAMES[1])
    observe(NAMES[1],"CHAMPAGNE","other")
    select(NAMES[0])
    observe(NAMES[0],"PLATINUM","returned")
    h["expect_state"](lambda s:s==chosen,"switch preserves exact profile data")
    adb("shell","am","force-stop",PACKAGE)
    h["launch"]()
    h["expect_state"](lambda s:s==chosen,"restart preserves exact profile data")
    observe(NAMES[0],"PLATINUM","restarted")
    print("PASS isolated theme persistence and exact restart state",flush=True)
    report.write_text(json.dumps({"observations":observations,"profile_isolation":True,"restart_preserved":True},indent=2)+"\n")


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--helper",type=Path)
    p.add_argument("--report",type=Path)
    a=p.parse_args()
    if a.self_test:
        self_test()
    else:
        assert a.helper and a.report
        scenario(a.helper,a.report)


if __name__=="__main__":
    main()
