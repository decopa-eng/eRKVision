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


def input_dispatcher_focus(dump):
    block = re.search(r"(?m)^  FocusedWindows:[ \t]*\n((?:    [^\n]+\n)+)", dump)
    if not block:
        return False
    rows = re.findall(r"(?m)^    displayId=0, name='([^']+)'$", block.group(1))
    return len(rows) == 1 and re.fullmatch(
        r"[0-9a-f]+ " + re.escape(PACKAGE) + r"/dev\.jdtech\.jellyfin\.MainActivity", rows[0]
    ) is not None


def owned_editor_ime(input_method, display):
    # API36 actual diagnostic 52091676893: after Back, the current
    # editor/service reports mInputShown=false, the display IME source
    # is invisible and zero height, but mIsInputViewShown remains true.
    # The latter is a view lifecycle flag, not display visibility.
    editors = re.findall(r"(?m)^  mCurrentEditorInfo:[ \t]*\n((?:    [^\n]+\n)+)", input_method)
    packages = re.findall(r"(?m)^    packageName=([^\s]+)", editors[0]) if len(editors) == 1 else []
    service = re.findall(r"(?m)^      mInputShown=(true|false)\b", input_method)
    view = re.findall(r"(?m)^  mIsInputViewShown=(true|false)\b", input_method)
    policy = re.findall(r"(?m)^\s*mIsImeShowing=(true|false)\b", display)
    sources = re.findall(r"(?m)^\s*InsetsSource\s+id=\S+\s+type=ime\b[^\n]*?\bvisible=(true|false)\b", display)
    heights = re.findall(r"(?m)^\s*mImeHeight=(\d+)\b", display)
    if packages != [PACKAGE] or len(service) != 1 or len(view) != 1 or len(policy) != 1 or len(sources) != 1 or len(heights) != 1:
        return None
    if service == ["false"] and policy == ["false"] and sources == ["false"] and heights == ["0"]:
        return False
    # Floating keyboard may have zero insets and policy=false. Actual
    # visible source and the current service/view must both confirm open.
    if service == ["true"] and view == ["true"] and sources == ["true"]:
        return True
    return None


def profile_editor(root, name, center, focused=True):
    # Actual release replay 52093080248: open IME reduced the app viewport
    # to y=600 and scrolled the heading away. The exact native profile
    # editor, enabled save and cancel still occupied one owned LinearLayout.
    # Recognize that form structurally, not by an unrelated top-of-page label.
    if root is None:
        return False
    parents = {child: parent for parent in root.iter() for child in parent}
    fields = [n for n in root.iter("node") if n.get("package") == PACKAGE
              and n.get("class") == "android.widget.EditText"
              and n.get("hint") == "Profil adı"
              and n.get("enabled") == "true"
              and (not focused or n.get("focused") == "true")
              and center(n.get("bounds", ""))]
    if len(fields) != 1 or fields[0].get("text") != name:
        return False
    form = parents.get(fields[0])
    if form is None or form.get("package") != PACKAGE or form.get("class") != "android.widget.LinearLayout":
        return False
    saves = [n for n in form.iter("node") if n.get("package") == PACKAGE
             and n.get("class") == "android.widget.Button"
             and n.get("text") == "Profil ekle" and n.get("enabled") == "true"
             and n.get("clickable") == "true" and center(n.get("bounds", ""))]
    cancels = [n for n in form.iter("node") if n.get("package") == PACKAGE
               and n.get("class") == "android.widget.Button"
               and n.get("text") == "İptal"]
    return len(saves) == len(cancels) == 1


def profile_editor_hint(input_method):
    blocks = re.findall(r"(?m)^  mCurrentEditorInfo:[ \t]*\n((?:    [^\n]+\n)+)", input_method)
    if len(blocks) != 1:
        return False
    return re.findall(r"(?m)^    hintText=(.*?) label=", blocks[0]) == ["Profil adı"]


def editor_context(root, name, center, input_method, heading_visible):
    # Only for the one guarded IME Back: the verified editor may be
    # occluded on the floating-keyboard variant. Exact text and enabled
    # save remain mandatory AFTER Back, before any navigation or save.
    if not profile_editor_hint(input_method):
        return False
    return profile_editor(root, name, center) or heading_visible


def preflight():
    root = ET.fromstring('<hierarchy><node package="'+PACKAGE+'" class="android.widget.EditText" enabled="true" focused="true" bounds="[1,1][9,9]"/></hierarchy>')
    assert focused_editor(root, bool)
    root[0].set("package", "foreign")
    assert not focused_editor(root, bool)
    assert app_owns_window_focus("  mCurrentFocus=Window{123 u0 "+PACKAGE+"/dev.jdtech.jellyfin.MainActivity}\n")
    assert not app_owns_window_focus("  mCurrentFocus=Window{123 u0 com.android.inputmethod/.InputMethod}\n")
    assert not app_owns_window_focus("mCurrentFocus=null")
    focus = "  FocusedWindows:\n    displayId=0, name='84f7d98 " + PACKAGE + "/dev.jdtech.jellyfin.MainActivity'\n  FocusRequests:\n"
    assert input_dispatcher_focus(focus)
    assert not input_dispatcher_focus(focus.replace(PACKAGE, "foreign"))
    assert not input_dispatcher_focus(focus.replace("displayId=0", "displayId=1"))
    assert not input_dispatcher_focus(focus.replace("  FocusRequests:", "    displayId=0, name='123 foreign/.Other'\n  FocusRequests:"))
    closed = "      mInputShown=false\n  mCurrentEditorInfo:\n    hintText=Profil adı label=null\n    packageName=" + PACKAGE + " fieldId=1\n  mIsInputViewShown=true mStatusIcon=0\n"
    display = "    mIsImeShowing=false\n    mImeHeight=0\n        InsetsSource id=3 type=ime frame=[0,0][0,0] visible=false flags= sideHint=NONE\n"
    assert owned_editor_ime(closed, display) is False
    assert owned_editor_ime(closed.replace("mInputShown=false", "mInputShown=true"), display) is None
    assert owned_editor_ime(closed, display.replace("visible=false", "visible=true")) is None
    assert owned_editor_ime(closed, display.replace("mImeHeight=0", "mImeHeight=480")) is None
    assert owned_editor_ime(closed.replace(PACKAGE, "foreign"), display) is None
    assert owned_editor_ime(closed, display + display) is None
    assert owned_editor_ime(closed.replace("mInputShown=false", "mInputShown=true"), display.replace("visible=false", "visible=true")) is True
    root = ET.fromstring('<hierarchy><node package="'+PACKAGE+'" class="android.widget.LinearLayout"><node package="'+PACKAGE+'" class="android.widget.EditText" hint="Profil adı" enabled="true" focused="true" text="SmokeOne" bounds="[48,231][1872,320]"/><node package="'+PACKAGE+'" class="android.widget.LinearLayout"><node package="'+PACKAGE+'" class="android.widget.Button" text="Profil ekle" enabled="true" clickable="true" bounds="[48,336][238,432]"/><node package="'+PACKAGE+'" class="android.widget.Button" text="İptal" enabled="false"/></node></node></hierarchy>')
    assert profile_editor(root, "SmokeOne", bool)
    assert not profile_editor(root, "SmokeTwo", bool)
    assert editor_context(root, "SmokeOne", bool, closed, False)
    assert not editor_context(root, "SmokeOne", bool, closed.replace("Profil adı", "foreign"), False)
    save = root[0][1][0]
    save.set("enabled", "false")
    assert not profile_editor(root, "SmokeOne", bool)
    save.set("enabled", "true")
    save.set("package", "foreign")
    assert not profile_editor(root, "SmokeOne", bool)
    save.set("package", PACKAGE)
    root[0][0].set("focused", "false")
    assert not profile_editor(root, "SmokeOne", bool)
    assert profile_editor(root, "SmokeOne", bool, focused=False)
    assert editor_context(None, "SmokeOne", bool, closed, True)
    assert not editor_context(None, "SmokeOne", bool, closed, False)
    print("PASS TV release exact editor, InputDispatcher and observed display IME guards", flush=True)


def retained_hub(root):
    # A previously verified retained profile pair can be visible while the
    # heading is scrolled out of the TV viewport. Require both exact labels
    # on distinct enabled, focusable, clickable app-owned controls; the
    # native name editor and one focused profile control identify the hub.
    if root is None:
        return False
    parents = {child: parent for parent in root.iter() for child in parent}
    controls = []
    for label in ("Seçili: SmokeOne", "SmokeTwo"):
        matches = [n for n in root.iter("node") if n.get("package") == PACKAGE
                   and n.get("text") == label and n.get("enabled") == "true"]
        if len(matches) != 1:
            return False
        control = parents.get(matches[0])
        if control is None or control.get("package") != PACKAGE or any(
                control.get(k) != "true" for k in ("clickable","enabled","focusable")):
            return False
        controls.append(control)
    if controls[0] is controls[1]:
        return False
    editors = [n for n in root.iter("node") if n.get("package") == PACKAGE
               and n.get("class") == "android.widget.EditText" and n.get("enabled") == "true"
               and "Profil adı" in (n.get("text"), n.get("hint"))]
    return len(editors) == 1 and sum(n.get("focused") == "true" for n in controls) == 1

def retained_hub_selftest():
    def fixture(pkg=PACKAGE, second="SmokeTwo", enabled="true", focused="true", editor=True):
        xml = '<hierarchy>'
        for label, focus in (("Seçili: SmokeOne","false"),(second,focused)):
            xml += (f'<node package="{pkg}" enabled="{enabled}" clickable="true" focusable="true" focused="{focus}">'
                    f'<node package="{pkg}" text="{label}" enabled="true"/></node>')
        if editor:
            xml += f'<node package="{pkg}" class="android.widget.EditText" text="Profil adı" enabled="true"/>'
        return ET.fromstring(xml + '</hierarchy>')
    assert retained_hub(fixture())
    assert not retained_hub(fixture(pkg="foreign"))
    assert not retained_hub(fixture(second="Seçili: SmokeTwo"))
    assert not retained_hub(fixture(enabled="false"))
    assert not retained_hub(fixture(focused="false"))
    assert not retained_hub(fixture(editor=False))
    assert not retained_hub(None)
    print("PASS retained TV hub structural guard", flush=True)


def prepare(source, target):
    preflight()
    retained_hub_selftest()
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
            # Reuse the already observed, retained hub; a second launch
            # checks a header that may be offscreen after focus traversal.
            launch = '    tvh["tv"]["launch_tv"]()'
            assert text.count(launch) == 1
            text = text.replace(launch, '    # Retained hub verified by the release scenario.')
            check = '    until(lambda: tv["own_household"](tree()),"app-owned household before remote traversal",60)'
            assert text.count(check) == 1
            text = text.replace(check, '    until(lambda: retained_hub(tree()),"exact retained profile hub before remote traversal",60)')
            # This private prepared helper is not the debug helper used by other gates.
            text = text.replace('def open_jellyfin():', "def retained_hub(root):\n    # A previously verified retained profile pair can be visible while the\n    # heading is scrolled out of the TV viewport. Require both exact labels\n    # on distinct enabled, focusable, clickable app-owned controls; the\n    # native name editor and one focused profile control identify the hub.\n    if root is None:\n        return False\n    parents = {child: parent for parent in root.iter() for child in parent}\n    controls = []\n    for label in (\"Seçili: SmokeOne\", \"SmokeTwo\"):\n        matches = [n for n in root.iter(\"node\") if n.get(\"package\") == PACKAGE\n                   and n.get(\"text\") == label and n.get(\"enabled\") == \"true\"]\n        if len(matches) != 1:\n            return False\n        control = parents.get(matches[0])\n        if control is None or control.get(\"package\") != PACKAGE or any(\n                control.get(k) != \"true\" for k in (\"clickable\",\"enabled\",\"focusable\")):\n            return False\n        controls.append(control)\n    if controls[0] is controls[1]:\n        return False\n    editors = [n for n in root.iter(\"node\") if n.get(\"package\") == PACKAGE\n               and n.get(\"class\") == \"android.widget.EditText\" and n.get(\"enabled\") == \"true\"\n               and \"Profil adı\" in (n.get(\"text\"), n.get(\"hint\"))]\n    return len(editors) == 1 and sum(n.get(\"focused\") == \"true\" for n in controls) == 1\n" + '\n\ndef open_jellyfin():')
            old = "import re\n"
            assert text.count(old) == 1
            text = text.replace(old, "import re\nimport json\nimport hashlib\n")
            old = "return (session[\"Id\"],ticks,state.get(\"PlayMethod\")) if source_id and ticks>0 and not state.get(\"IsPaused\",True) else None"
            assert text.count(old) == 1
            text = text.replace(old, "return (session[\"Id\"],ticks,state.get(\"PlayMethod\"),source_id) if source_id and ticks>0 and not state.get(\"IsPaused\",True) else None")
            old = "        assert foreground()\n        if decoder_evidence:"
            assert text.count(old) == 1
            text = text.replace(old, "        assert foreground()\n        # Record only synthetic session/source digests and exact observed\n        # positions, before decoder finish, so a decoder failure cannot\n        # conceal the already-observed server-side state.\n        digest = lambda value: hashlib.sha256(value.encode(\"utf-8\")).hexdigest()\n        assert first[0] == last[0] and first[3] == last[3] == sources[(width,height)]\n        assert last[1] - first[1] >= 30_000_000 and last[2] == \"DirectPlay\"\n        report = {\"dimensions\": [width,height], \"expected_source_sha256\": digest(sources[(width,height)]),\n                  \"first\": {\"session_sha256\": digest(first[0]), \"source_sha256\": digest(first[3]), \"position_ticks\": first[1], \"method\": first[2]},\n                  \"last\": {\"session_sha256\": digest(last[0]), \"source_sha256\": digest(last[3]), \"position_ticks\": last[1], \"method\": last[2]}}\n        Path(\"evidence\",f\"tv-{width}x{height}-session.json\").write_text(json.dumps(report,indent=2)+\"\\n\")\n        if decoder_evidence:")
            old = "        until(lambda: not active(),\"normal server playback stop\",60)"
            assert text.count(old) == 1
            text = text.replace(old, "        until(lambda: not active(),\"normal server playback stop\",60)\n        report[\"normal_stop_observed\"] = True\n        Path(\"evidence\",f\"tv-{width}x{height}-session.json\").write_text(json.dumps(report,indent=2)+\"\\n\")")
        elif name == "jellyfin-decoder-evidence.py":
            old = 'assert package == "com.decopa.erkvision.debug"'
            assert text.count(old) == 1
            text = text.replace(old, f'assert package == "{PACKAGE}"')
            old = "        self.adb(\"logcat\", \"-c\")"
            assert text.count(old) == 1
            text = text.replace(old, "        crash = self.adb(\"logcat\", \"-b\", \"crash\", \"-d\").stdout\n        (self.directory / f\"{self.role}-{width}x{height}-prestage-crash.txt\").write_text(crash)\n        assert not crash.strip(), \"Unexpected crash before decoder stage\"\n        # VideoEvidence is emitted to the main buffer. Keep the crash\n        # buffer intact through both stages.\n        self.adb(\"logcat\", \"-b\", \"main\", \"-c\")")
            old = "self.adb(\"logcat\", \"-d\", \"-v\", \"raw\", \"--pid=\"+self.pid,"
            assert text.count(old) == 1
            text = text.replace(old, "self.adb(\"logcat\", \"-b\", \"main\", \"-d\", \"-v\", \"raw\", \"--pid=\"+self.pid,")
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
        last = None
        def observation():
            nonlocal last
            root = tree()
            input_dump = adb("shell", "dumpsys", "input", check=False)
            ime = adb("shell", "dumpsys", "input_method", check=False)
            display = adb("shell", "dumpsys", "activity", "activities", check=False)
            for label, raw in (("input", input_dump), ("ime", ime), ("display", display)):
                record.with_name(name + "-" + label + ".txt").write_text(raw.stdout)
            if root is not None:
                record.with_name(name + "-ui.xml").write_bytes(ET.tostring(root, encoding="utf-8"))
            focus = input_dump.returncode == 0 and input_dispatcher_focus(input_dump.stdout)
            visibility = owned_editor_ime(ime.stdout, display.stdout) if ime.returncode == display.returncode == 0 else None
            heading = root is not None and tv["own_household"](root)
            exact = profile_editor(root, name, center)
            context = ime.returncode == 0 and editor_context(root, name, center, ime.stdout, heading)
            row = (focus, visibility, context, exact)
            if last != row:
                print("TV release editor (focus, IME, profile form context, exact enabled editor):", row, flush=True)
                last = row
            return row

        previous = None
        deadline = time.monotonic() + 40
        admitted = False
        while time.monotonic() < deadline:
            current = observation()
            if current == previous and current[:3] == (True, False, True) and current[3]:
                admitted = True
                break
            if current == previous and current[:3] == (True, True, True):
                # Re-read owner and visibility immediately before the only Back.
                if observation()[:3] == (True, True, True):
                    tv["key"](4)
                    print("PASS guarded observed TV keyboard dismissal", flush=True)
                    previous = None
                    deadline = time.monotonic() + 35
                    while time.monotonic() < deadline:
                        current = observation()
                        if current == previous == (True, False, True, True):
                            admitted = True
                            break
                        previous = current
                        time.sleep(.35)
                    break
            previous = current
            time.sleep(.35)
        assert admitted, "Exact owned TV editor, enabled save and closed display IME not observed"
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
            # Moving focus may clear editor focus, but must not change the
            # pending value, form ownership, or the unique enabled save.
            until(lambda: profile_editor(tree(), name, tv["phone"]["center"], focused=False),
                  "exact profile form immediately before D-pad save", 20)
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
        root = until(lambda: (r if retained_hub(r := tree()) else None), "exact retained profile hub", 20)
        record.with_name("retained-hub.xml").write_bytes(ET.tostring(root, encoding="utf-8"))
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
