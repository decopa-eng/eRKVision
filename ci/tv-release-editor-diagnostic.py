"""Capture actual release TV input/focus boundary without a second build.

No data reset, root, run-as, blind Back, or simulated profile acceptance.
Only a fresh synthetic API36 x86_64 Google TV CI emulator is admitted.
"""
import argparse
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.decopa.erkvision"
NAME = "SmokeOne"
DUMPS = (("window","windows"), ("input_method",), ("input",), ("activity","activities"))


def capture(tv, directory, stage):
    directory.mkdir(parents=True, exist_ok=True)
    # Preserve raw evidence, including command exit status, even on failed guards.
    info = {}
    for command in DUMPS:
        result = tv["adb"]("shell","dumpsys",*command,check=False)
        name = "-".join(command)
        (directory/(stage+"-"+name+".txt")).write_text(result.stdout)
        info[name] = {"status":result.returncode,"stderr":result.stderr[:2000]}
    root = tv["tree"]()
    (directory/(stage+"-ui.xml")).write_bytes(ET.tostring(root,encoding="utf-8") if root is not None else b"<unavailable/>")
    shot = subprocess.run(["adb","exec-out","screencap","-p"],capture_output=True,timeout=25)
    if shot.returncode == 0 and shot.stdout.startswith(b"\x89PNG\r\n\x1a\n"):
        (directory/(stage+".png")).write_bytes(shot.stdout)
    info["screenshot_status"] = shot.returncode
    (directory/(stage+"-capture.json")).write_text(json.dumps(info,indent=2)+"\n")
    return root


def focused_app(input_dump):
    # InputDispatcher's actual display-0 focus, not WindowManager's optional
    # mCurrentFocus field (absent in the captured API36 windows dump).
    block = re.search(r"(?m)^  FocusedWindows:\s*\n((?:    [^\n]+\n)+)", input_dump)
    if not block:
        return False
    rows = re.findall(r"(?m)^    displayId=0, name='([^']+)'$", block.group(1))
    return len(rows)==1 and re.fullmatch(r"[0-9a-f]+ "+re.escape(PACKAGE)+r"/dev\.jdtech\.jellyfin\.MainActivity",rows[0]) is not None


def editor_ime(input_method):
    blocks=re.findall(r"(?m)^  mCurrentEditorInfo:[ \t]*\n((?:    [^\n]+\n)+)",input_method)
    editors=re.findall(r"(?m)^    packageName=([^\s]+)",blocks[0]) if len(blocks)==1 else []
    service=re.findall(r"(?m)^      mInputShown=(true|false)\b",input_method)
    view=re.findall(r"(?m)^  mIsInputViewShown=(true|false)\b",input_method)
    if editors!=[PACKAGE] or len(service)!=1 or len(view)!=1 or service!=view:
        return None
    return service[0]=="true"


def self_test():
    focus="  FocusedWindows:\n    displayId=0, name='1581f8f "+PACKAGE+"/dev.jdtech.jellyfin.MainActivity'\n  FocusRequests:\n"
    shown="  mCurrentEditorInfo:\n    inputType=0x4001 imeOptions=0x10000006\n    hintText=Profil adı label=null\n    packageName="+PACKAGE+" fieldId=1\n      mInputShown=true\n  mIsInputViewShown=true mStatusIcon=0\n"
    assert focused_app(focus)
    assert not focused_app(focus.replace(PACKAGE,"foreign"))
    assert not focused_app(focus.replace("displayId=0","displayId=1"))
    assert not focused_app(focus.replace("  FocusRequests:","    displayId=0, name='123 foreign/.Other'\n  FocusRequests:"))
    assert editor_ime(shown) is True
    assert editor_ime(shown.replace("=true","=false")) is False
    assert editor_ime(shown.replace("mInputShown=true","mInputShown=false")) is None
    assert editor_ime(shown.replace(PACKAGE,"foreign")) is None
    print("PASS input dispatcher focus and current editor IME self-test",flush=True)


def scenario(helper, release_helper, directory):
    assert os.environ.get("CI") == "true"
    assert os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    tv = runpy.run_path(str(helper/"tv-profile-smoke.py"))
    release = runpy.run_path(str(release_helper))
    assert tv["PACKAGE"] == release["PACKAGE"] == PACKAGE
    adb = tv["adb"]
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip()=="36"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip()=="x86_64"
    assert "android.software.leanback" in adb("shell","pm","list","features").stdout
    assert not directory.exists()
    directory.mkdir(parents=True)
    result = {"source_scope":"single optimized release APK","profile_saved":False,
              "upgrade_tested":False,"status":"incomplete"}
    try:
        tv["launch_tv"]()
        capture(tv,directory,"launched")
        tv["focus"]("Profil adı",editable=True)
        root = capture(tv,directory,"before-input")
        assert release["focused_editor"](root,tv["phone"]["center"]),"Unique owned editor missing before input"
        adb("shell","input","text",NAME)
        # A false reading immediately after input may precede the opening
        # animation. Poll raw current-editor state and exact UI together.
        deadline=time.monotonic()+35
        previous=None
        admitted=False
        while time.monotonic()<deadline:
            root=tv["tree"]()
            hub=tv["own_household"](root)
            exact=tv["name_and_hub_visible"](root,NAME)
            inp=adb("shell","dumpsys","input",check=False)
            ime=adb("shell","dumpsys","input_method",check=False)
            (directory/"guard-input-raw.txt").write_text(inp.stdout)
            (directory/"guard-ime-raw.txt").write_text(ime.stdout)
            focus=inp.returncode==0 and focused_app(inp.stdout)
            state=editor_ime(ime.stdout) if ime.returncode==0 else None
            result.update(ime=state,household_visible=hub,exact_name_visible=exact,input_focus=focus)
            observation=(focus,hub,state,exact)
            if observation==previous and focus and hub:
                if state is True:
                    # Re-read both owners immediately before the sole Back.
                    now_input=adb("shell","dumpsys","input",check=False)
                    now_ime=adb("shell","dumpsys","input_method",check=False)
                    (directory/"pre-back-input.txt").write_text(now_input.stdout)
                    (directory/"pre-back-ime.txt").write_text(now_ime.stdout)
                    if now_input.returncode==0 and now_ime.returncode==0 and focused_app(now_input.stdout) and editor_ime(now_ime.stdout) is True:
                        tv["key"](4)
                        result["guarded_back"]=True
                        admitted=True
                        break
                elif state is False and exact:
                    admitted=True
                    break
            previous=observation
            time.sleep(.35)
        capture(tv,directory,"after-input")
        if not admitted:
            result["status"]="guard_or_name_unresolved"
            return
        def exact_hidden():
            root=tv["tree"]()
            inp=adb("shell","dumpsys","input",check=False)
            ime=adb("shell","dumpsys","input_method",check=False)
            return (inp.returncode==0 and ime.returncode==0 and focused_app(inp.stdout)
                    and editor_ime(ime.stdout) is False and tv["name_and_hub_visible"](root,NAME))
        tv["until"](exact_hidden,"exact name, owned focus and closed IME",35)
        root = capture(tv,directory,"after-ime")
        if not tv["name_and_hub_visible"](root,NAME):
            result["status"]="exact_name_not_observed"
            return
        result["status"]="exact_name_observed_without_save"
        print("PASS observed exact input after IME handling; no profile saved",flush=True)
    finally:
        (directory/"result.json").write_text(json.dumps(result,indent=2)+"\n")
        capture(tv,directory,"final")


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--helper",type=Path)
    p.add_argument("--release-helper",type=Path)
    p.add_argument("--directory",type=Path)
    a=p.parse_args()
    if a.self_test:
        self_test()
    else:
        assert a.helper and a.release_helper and a.directory
        scenario(a.helper,a.release_helper,a.directory)


if __name__=="__main__":
    main()
