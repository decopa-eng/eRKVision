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

PACKAGE = "com.decopa.erkvision"
PROFILES = ("SmokeOne", "SmokeTwo")


def prepare(source, target):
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

    def verify():
        # Focus traverses the real D-pad graph; the selected profile's label
        # is distinct from the other profile's ordinary name.
        owned_focus("Seçili: " + PROFILES[0])
        owned_focus(PROFILES[1])
        owned_focus("Seçili: " + PROFILES[0])
        return {"profiles": list(PROFILES), "selected": PROFILES[0]}

    tv["launch_tv"]()
    if stage == "before":
        assert not record.exists()
        for name in PROFILES:
            tv["enter_name"](name)
            tv["click"]("Profil ekle")
            # A newly created profile can already be selected.
            def present():
                root = tree()
                return root is not None and any(
                    n.get("package") == PACKAGE and
                    n.get("text") in (name, "Seçili: " + name)
                    and n.get("class") != "android.widget.EditText"
                    for n in root.iter("node"))
            until(present, "created TV profile " + name)
        # Determine current selection before any switch.
        root = tree()
        assert root is not None
        selected = any(n.get("package") == PACKAGE and
                       n.get("text") == "Seçili: " + PROFILES[0] for n in root.iter("node"))
        if not selected:
            owned_focus(PROFILES[0])
            tv["key"](23)
        record.write_text(json.dumps(verify(), indent=2) + "\n")
        print("PASS optimized TV baseline D-pad profiles and selection", flush=True)
        adb("shell", "am", "force-stop", PACKAGE)
    else:
        expected = json.loads(record.read_text())
        assert expected == verify()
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
