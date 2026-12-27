"""Verify TV release upgrade using only UI and a disposable emulator.

Prepare copies of pinned, previously accepted debug helpers, changing package
identity and removing the version scenario's initial data clear. No production
source, private database, root or run-as access is required.
"""
import argparse
import json
import os
from pathlib import Path
import runpy
import re
import xml.etree.ElementTree as ET
import time

PACKAGE = "com.decopa.erkvision"
PROFILES = ("SmokeOne", "SmokeTwo")


def focused_editor(root, center):
    if root is None:
        return False
    nodes = [n for n in root.iter("node") if n.get("package") == PACKAGE
             and n.get("class") == "android.widget.EditText" and n.get("enabled") == "true"
             and n.get("focused") == "true" and center(n.get("bounds", ""))]
    return len(nodes) == 1


def app_owns_window_focus(dump):
    matches = re.findall(r"(?m)^\s*mCurrentFocus=Window\{[^{}\n]*\bu\d+\s+([^\s}/]+?)/[^{}\n]+\}", dump)
    return matches == [PACKAGE]


def preflight():
    root = ET.fromstring('<hierarchy><node package="'+PACKAGE+'" class="android.widget.EditText" enabled="true" focused="true" bounds="[1,1][9,9]"/></hierarchy>')
    assert focused_editor(root, bool)
    root[0].set("package", "foreign")
    assert not focused_editor(root, bool)
    assert app_owns_window_focus("  mCurrentFocus=Window{123 u0 "+PACKAGE+"/dev.jdtech.jellyfin.MainActivity}\n")
    assert not app_owns_window_focus("  mCurrentFocus=Window{123 u0 com.android.inputmethod/.InputMethod}\n")
    assert not app_owns_window_focus("mCurrentFocus=null")
    print("PASS TV release editor and window guard self-test", flush=True)


def prepare(source, target):
    preflight()
    target.mkdir(parents=True, exist_ok=False)
    files = (
        "phone-profile-smoke.py", "tv-profile-smoke.py",
        "jellyfin-phone-smoke.py", "jellyfin-tv-smoke.py",
        "jellyfin-cross-device-smoke.py", "jellyfin-version-tv-smoke.py",
        "jellyfin-decoder-evidence.py",
    )
    for name in files:
        text = (source / name).read_text()
        if name == "phone-profile-smoke.py":
            old = 'PACKAGE = "com.decopa.erkvision.debug"'
            assert text.count(old) == 1
            text = text.replace(old, f'PACKAGE = "{PACKAGE}"')
        elif name == "jellyfin-version-tv-smoke.py":
            old = '    adb("shell","pm","clear",PACKAGE)'
            assert text.count(old) == 1
            # Preserve the exact installed household after upgrade.
            text = text.replace(old, '    # Release upgrade: retain existing app data.')
        elif name == "jellyfin-decoder-evidence.py":
            old = 'assert package == "com.decopa.erkvision.debug"'
            assert text.count(old) == 1
            text = text.replace(old, f'assert package == "{PACKAGE}"')
        compile(text, name, "exec")
        (target / name).write_text(text)


def scenario(stage, helper, record):
    assert os.environ.get("CI") == "true"
    assert os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    tv = runpy.run_path(str(helper / "tv-profile-smoke.py"), run_name="release_tv_helpers")
    assert tv["PACKAGE"] == PACKAGE
    adb, tree, until = (tv[k] for k in ("adb", "tree", "until"))
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.build.version.sdk").stdout.strip() == "36"
    assert "android.software.leanback" in adb("shell", "pm", "list", "features").stdout

    def owned_focus(label):
        started = time.monotonic()
        tv["focus"](label)
        def matches():
            root = tree()
            return root is not None and any(
                n.get("package") == PACKAGE and n.get("focused") == "true"
                and n.get("enabled") == "true"
                and n.get("class") != "android.widget.EditText"
                and any(c.get("package") == PACKAGE and label in (c.get("text"), c.get("content-desc"))
                        for c in n.iter("node")) for n in root.iter("node"))
        until(matches, "owned TV profile control: " + label, 20)
        print(f"PASS TV owned focus {label}: {time.monotonic() - started:.1f}s", flush=True)

    def enter_name(name):
        # The TV IME can cover the app's native editor so uiautomator omits it
        # even while the app remains the focused window. Verify the editor
        # before input, then inspect the exact value after a guarded dismissal.
        tv["focus"]("Profil adı", editable=True)
        center = tv["phone"]["center"]
        until(lambda: focused_editor(tree(), center), "owned focused TV editor", 20)
        adb("shell", "input", "text", name)
        state = tv["stable_ime_state"](tv["ime_state"])
        root = tree()
        if state is True and not tv["name_and_hub_visible"](root, name):
            assert tv["own_household"](root), "Household lost during IME input"
            assert app_owns_window_focus(adb("shell", "dumpsys", "window", "windows").stdout), "App window focus lost"
            # This Back is allowed only on an observed open IME, not a blind
            # input retry. Never save until the exact text is independently visible.
            tv["key"](4)
            until(lambda: tv["stable_ime_state"](tv["ime_state"]) is False,
                  "observed open IME closed", 25)
            print("PASS guarded occluded TV editor keyboard dismissal", flush=True)
        else:
            until(lambda: tv["entered_name"](tree(), name), "exact TV name", 30)
            tv["dismiss_open_keyboard"](name)
        until(lambda: tv["name_and_hub_visible"](tree(), name),
              "exact TV name and household visible after IME", 30)
        print("PASS TV exact name before save: " + name, flush=True)

    def verify_after_upgrade():
        # Both controls must be freshly observed after the actual install -r.
        # Focus navigation does not select a profile; no corrective click.
        owned_focus("Seçili: " + PROFILES[0])
        owned_focus(PROFILES[1])
        return {"profiles": list(PROFILES), "selected": PROFILES[0]}

    tv["launch_tv"]()
    if stage == "before":
        assert not record.exists()
        for index, name in enumerate(PROFILES):
            enter_name(name)
            owned_focus("Profil ekle")
            tv["key"](23)
            # Creation selects the first profile only (HouseholdProfileService.create).
            # Save can scroll the hub to media controls, so a passive viewport
            # predicate cannot distinguish a missing profile from an offscreen one.
            label = "Seçili: " + name if index == 0 else name
            owned_focus(label)
            print("PASS created and focused TV profile:", label, flush=True)
        # The second profile was just verified via owned_focus. Recheck
        # the first remains selected after its creation; no redundant full scan.
        owned_focus("Seçili: " + PROFILES[0])
        record.write_text(json.dumps({"profiles": list(PROFILES), "selected": PROFILES[0]}, indent=2) + "\n")
        print("PASS optimized TV baseline D-pad profiles and selection", flush=True)
        adb("shell", "am", "force-stop", PACKAGE)
    else:
        expected = json.loads(record.read_text())
        assert expected == verify_after_upgrade()
        record.with_name("ui-after.json").write_text(json.dumps(expected, indent=2) + "\n")
        print("PASS same-signer TV update preserves both profiles and selection", flush=True)
        # No clear or uninstall between the profile assertion and playback.
        # Login is first performed on the updated APK, not part of retention.
        runpy.run_path(str(helper / "jellyfin-version-tv-smoke.py"), run_name="__main__")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("stage", choices=("prepare", "before", "after"))
    p.add_argument("--source", type=Path)
    p.add_argument("--helper", type=Path, required=True)
    p.add_argument("--record", type=Path)
    a = p.parse_args()
    if a.stage == "prepare":
        assert a.source is not None
        prepare(a.source, a.helper)
    else:
        assert a.record is not None
        scenario(a.stage, a.helper, a.record)


if __name__ == "__main__":
    main()
