"""Actual D-pad launch-screen selection on a fresh synthetic API36 TV emulator.

No picker, server, state injection or real data. Empty-list navigation only;
nonempty records and locked profile behavior are independently tested on phone.
"""
import argparse
import json
import os
from pathlib import Path
import runpy
import subprocess
import xml.etree.ElementTree as ET

PACKAGE = "com.decopa.erkvision.debug"
NAMES = ("TvLaunchOne", "TvLaunchTwo")
RETURN = "Ana merkeze dön"
EMPTY = "Bu filtreye uygun yerel video kaydı yok."


def owned_focus(root, label):
    if root is None:
        return False
    matches = []
    for n in root.iter("node"):
        if n.get("package") != PACKAGE or n.get("enabled") != "true" or n.get("focused") != "true":
            continue
        if n.get("class") == "android.widget.EditText":
            continue
        if any(c.get("package") == PACKAGE and label in (c.get("text"), c.get("content-desc")) for c in n.iter("node")):
            matches.append(n)
    return len(matches) == 1


def self_test():
    root = ET.fromstring('<hierarchy><node package="'+PACKAGE+'" focused="true" enabled="true"><node package="'+PACKAGE+'" text="Ana merkeze dön"/></node></hierarchy>')
    assert owned_focus(root, RETURN)
    assert not owned_focus(root, "other")
    root[0][0].set("package", "foreign")
    assert not owned_focus(root, RETURN)
    root[0][0].set("package", PACKAGE)
    root[0].set("enabled","false")
    assert not owned_focus(root, RETURN)
    root[0].set("enabled","true")
    root[0].set("class","android.widget.EditText")
    assert not owned_focus(root, RETURN)
    print("PASS unique owned TV focus guard", flush=True)


def scenario(helper_dir, report):
    tv=runpy.run_path(str(helper_dir/"tv-profile-smoke.py"))
    launch=runpy.run_path(str(helper_dir/"profile-launch-phone-smoke.py"))
    h=tv["phone"]
    assert tv["PACKAGE"]==launch["PACKAGE"]==PACKAGE
    assert os.environ.get("CI")=="true" and os.environ.get("ANDROID_SERIAL")=="emulator-5554"
    adb,tree,until,snapshot=(tv[k] for k in ("adb","tree","until","snapshot"))
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip()=="36"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip()=="x86_64"
    assert "android.software.leanback" in adb("shell","pm","list","features").stdout
    phases=[]

    def own(label, root=None):
        return h["own_visible_text"](tree() if root is None else root,label)
    def focus(label):
        tv["focus"](label)
        until(lambda:owned_focus(tree(),label),"owned TV focus "+label,20)
    def click(label):
        focus(label)
        tv["key"](23)
    def capture(phase):
        root=until(tree,"TV "+phase+" hierarchy")
        report.with_name(phase+".xml").write_bytes(ET.tostring(root,encoding="utf-8"))
        shot=subprocess.run(["adb","exec-out","screencap","-p"],check=True,capture_output=True,timeout=25).stdout
        assert shot.startswith(b"\x89PNG\r\n\x1a\n")
        report.with_name(phase+".png").write_bytes(shot)
        phases.append(phase)
        print("PASS TV launch view "+phase,flush=True)
    def hub(name):
        focus("Seçili: "+name)
        assert not own(RETURN)
    def select(name):
        click(name)
        tv["expect_state"](lambda s:s["activeId"]==ids[name],"TV selected "+name)
    def set_preference(name,choice,value):
        before=snapshot()
        click("Açılış ekranı: Ana merkez")
        click(choice)
        wanted=launch["expected_preference"](before,name,value)
        tv["expect_state"](lambda s:s==wanted,"TV exact preference-only mutation")
        until(lambda:owned_focus(tree(),"Seçili: "+name),"automatic active-profile focus after preference save",25)
        print("PASS TV automatic active profile focus after preference save",flush=True)
        hub(name)
    def landing(filter_label,phase):
        # D-pad reaches an actual control on the new view. Selected filter
        # is intentionally disabled, so inspect its semantics instead.
        focus(RETURN)
        until(lambda:launch["selected_filter"](tree(),filter_label),"TV selected "+filter_label,25)
        until(lambda:own(EMPTY),"TV empty filtered view",25)
        root=until(tree,"TV owned landing")
        assert not own("Kapat ve konumu kaydet",root)
        capture(phase)
    def verify_return(name):
        until(lambda:owned_focus(tree(),"Seçili: "+name),"automatic active-profile focus after landing return",25)
        print("PASS TV automatic active profile focus after landing return",flush=True)
        hub(name)
    def restart(expected):
        adb("shell","am","force-stop",PACKAGE)
        tv["launch_tv"]()
        tv["expect_state"](lambda s:s==expected,"TV exact restart state")

    tv["launch_tv"]()
    initial=snapshot()
    assert initial is None or not initial.get("profiles") and not initial.get("viewing")
    for i,name in enumerate(NAMES):
        tv["enter_name"](name)
        click("Profil ekle")
        state=tv["expect_state"](lambda s:tv["names"](s)==set(NAMES[:i+1]),"TV create "+name)
        assert not state.get("viewing")
        # After native save, no directional key is allowed to manufacture
        # this observation. Verify the product restores Compose focus itself.
        until(lambda:owned_focus(tree(),"Seçili: "+NAMES[0]),"automatic active-profile focus after TV save",25)
        print("PASS TV automatic active profile focus after save",flush=True)
    ids={p["name"]:p["id"] for p in snapshot()["profiles"]}
    assert len(set(ids.values()))==2 and snapshot()["activeId"]==ids[NAMES[0]]
    hub(NAMES[0])
    set_preference(NAMES[0],"Favoriler","FAVORITES")
    select(NAMES[1])
    until(lambda:owned_focus(tree(),"Seçili: "+NAMES[1]),"automatic active-profile focus after selection",25)
    print("PASS TV automatic active profile focus after selection",flush=True)
    hub(NAMES[1])
    set_preference(NAMES[1],"Kaldığın yerden devam","CONTINUE_WATCHING")
    select(NAMES[0])
    landing("Favoriler","tv-first-favorites")
    click(RETURN)
    verify_return(NAMES[0])
    select(NAMES[1])
    landing("İzlemeye devam et","tv-other-progress")
    expected=snapshot()
    restart(expected)
    landing("İzlemeye devam et","tv-restart-progress")
    # Focused app-owned return action and no text editor/IME input.
    # Explicit remote Back exercises the actual BackHandler.
    tv["key"](4)
    verify_return(NAMES[1])
    capture("tv-back-to-hub")
    assert snapshot()==expected
    select(NAMES[0])
    landing("Favoriler","tv-returned-favorites")
    click(RETURN)
    verify_return(NAMES[0])
    final=snapshot()
    assert final==dict(expected,activeId=ids[NAMES[0]])
    assert not final.get("viewing")
    report.write_text(json.dumps({"phases":phases,"profiles":2,"empty_records":True,
        "preferences_isolated":True,"restart_preserved":True,
        "dpad_return_and_back":True},indent=2)+"\n")


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--helper-dir",type=Path)
    p.add_argument("--report",type=Path)
    a=p.parse_args()
    if a.self_test:
        self_test()
    else:
        assert a.helper_dir and a.report
        scenario(a.helper_dir,a.report)


if __name__=="__main__":
    main()
