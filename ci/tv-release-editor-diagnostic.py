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
        # Reproduce the failing guard using the exact same release helper.
        state = tv["stable_ime_state"](tv["ime_state"])
        root = tv["tree"]()
        hub = tv["own_household"](root)
        exact = tv["name_and_hub_visible"](root,NAME)
        window = adb("shell","dumpsys","window","windows",check=False)
        (directory/"guard-window-raw.txt").write_text(window.stdout)
        guard = window.returncode==0 and release["app_owns_window_focus"](window.stdout)
        result.update(ime=state,household_visible=hub,exact_name_visible=exact,
                      window_command_status=window.returncode,original_window_guard=guard)
        capture(tv,directory,"after-input")
        # No input action from an unknown foreground owner or unknown IME.
        if state is True and not exact:
            if not hub or not guard:
                result["status"]="original_guard_rejected"
                print("DIAGNOSTIC original guard rejected; raw dumps retained; no Back",flush=True)
                return
            tv["key"](4)
            tv["until"](lambda:tv["stable_ime_state"](tv["ime_state"]) is False,
                        "observed keyboard closed",25)
        elif state is True and exact:
            tv["dismiss_open_keyboard"](NAME)
        elif state is None:
            result["status"]="ime_unresolved"
            return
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
    p.add_argument("--helper",type=Path,required=True)
    p.add_argument("--release-helper",type=Path,required=True)
    p.add_argument("--directory",type=Path,required=True)
    a=p.parse_args()
    scenario(a.helper,a.release_helper,a.directory)


if __name__=="__main__":
    main()
