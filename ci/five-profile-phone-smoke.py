"""Five real phone profiles, edit/restart/delete and same-title isolation.

Only on a fresh synthetic debug emulator. Read-only run-as snapshots corroborate
UI actions; no store injection, device reset or real user data.
"""
import argparse
import copy
import json
import os
from pathlib import Path
import re
import runpy
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.decopa.erkvision.debug"
NAMES = ("CinemaOne", "CinemaTwo", "CinemaThree", "CinemaFour", "CinemaFive")
FILENAME = "erkvision-five-profile-fixture.mp4"


def editor(root, center, expected=None):
    if root is None:
        return None
    fields = [n for n in root.iter("node") if
              n.get("package") == PACKAGE and n.get("class") == "android.widget.EditText"
              and n.get("enabled") == "true" and center(n.get("bounds", ""))
              and (expected is None or n.get("text") == expected)]
    return center(fields[0].get("bounds", "")) if len(fields) == 1 else None


def records(state):
    rows = state.get("viewing", [])
    assert all(row["media"]["provider"] == "local-document" for row in rows)
    by_profile = {row["profileId"]: row for row in rows}
    assert len(by_profile) == len(rows)
    return by_profile


def require_unchanged(previous, current, allowed):
    assert {k: v for k, v in previous.items() if k not in allowed} == {
        k: v for k, v in current.items() if k not in allowed}


def self_test():
    root = ET.fromstring('<hierarchy><node package="foreign" class="android.widget.EditText" enabled="true" text="CinemaOne" bounds="[1,1][5,5]"/><node package="'+PACKAGE+'" class="android.widget.EditText" enabled="true" text="CinemaOne" bounds="[5,5][9,9]"/></hierarchy>')
    center = lambda s: s if s else None
    assert editor(root, center, "CinemaOne") == "[5,5][9,9]"
    assert editor(root, center, "different") is None
    root.append(copy.deepcopy(root[-1]))
    assert editor(root, center, "CinemaOne") is None
    require_unchanged({"a": 1, "b": 2}, {"a": 3, "b": 2}, {"a"})
    try:
        require_unchanged({"a": 1, "b": 2}, {"a": 3, "b": 4}, {"a"})
    except AssertionError:
        pass
    else:
        raise AssertionError("cross-profile change accepted")
    print("PASS profile editor and isolation self-test", flush=True)


def scenario(helper, video, report):
    h = runpy.run_path(str(helper))
    assert h["PACKAGE"] == PACKAGE and os.environ.get("CI") == "true"
    assert os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    adb, tree, until, tap, snapshot = (h[k] for k in ("adb", "tree", "until", "tap", "snapshot"))
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.build.version.sdk").stdout.strip() == "35"
    assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
    h["launch"]()
    initial = snapshot()
    assert initial is None or not initial.get("profiles") and not initial.get("viewing")

    def own(label):
        return h["own_visible_text"](tree(), label)

    def show(label):
        h["reveal_household_text"](label, "app-owned " + label)

    def edit_name(name, old=None):
        for direction in ("down", "up"):
            for _ in range(7):
                pos = editor(tree(), h["center"], old)
                if pos:
                    break
                start, end = ("1510", "530") if direction == "down" else ("530", "1510")
                adb("shell", "input", "swipe", "540", start, "540", end, "400")
            else:
                continue
            break
        pos = until(lambda: editor(tree(), h["center"], old), "unique owned profile editor")
        adb("shell", "input", "tap", str(pos[0]), str(pos[1]))
        if old is not None:
            adb("shell", "input", "keyevent", "123")
            adb("shell", "input", "keyevent", *["67"] * len(old))
        adb("shell", "input", "text", name)
        until(lambda: editor(tree(), h["center"], name), "exact entered profile name")
        ime = adb("shell", "dumpsys", "input_method").stdout
        if re.search(r"(?:mInputShown|mIsInputViewShown)=true", ime):
            adb("shell", "input", "keyevent", "4")

    def select(name, expected_id):
        current = snapshot()
        if current["activeId"] != expected_id:
            tap(name)
        h["expect_state"](lambda state: state["activeId"] == expected_id, "select " + name)
        show("Seçili: " + name)

    def stable_read():
        return until(snapshot, "persisted synthetic profile state")

    created = {}
    for name in NAMES:
        edit_name(name)
        tap("Profil ekle")
        expected = set(created) | {name}
        current = h["expect_state"](lambda s: h["names"](s) == expected, "create " + name)
        created[name] = next(p["id"] for p in current["profiles"] if p["name"] == name)
        assert len(set(created.values())) == len(created)
        assert current["activeId"] == created[NAMES[0]]
        assert not current.get("viewing")
        print("PASS created independent profile " + name, flush=True)
    assert len(created) == 5

    remote = "/sdcard/Download/" + FILENAME
    adb("shell", "mkdir", "-p", "/sdcard/Download")
    adb("push", str(video), remote, timeout=60)
    adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
        "-d", "file://" + remote, check=False)
    seen = {}
    for index, (name, pid) in enumerate(created.items()):
        select(name, pid)
        show("Favoriler: 0 · İzleme kayıtları: 0")
        before = records(stable_read())
        assert pid not in before
        h["choose_video"](FILENAME)
        until(lambda: own("İlk görüntü alındı · Video boyutu: 640 × 360"), "real first frame")
        until(lambda: (row if (row := h["local_record"](pid)) and row.get("positionMs", 0) >= 3000 else None),
              "advancing profile checkpoint", seconds=55)
        favorite = index % 2 == 0
        if favorite:
            tap("Favorilere ekle", scroll=False)
            until(lambda: own("Favorilerden çıkar"), "favorite state")
        tap("Kapat ve konumu kaydet", scroll=False)
        show(f"Favoriler: {int(favorite)} · İzleme kayıtları: 1")
        after = records(stable_read())
        row = after[pid]
        assert 3000 <= row["positionMs"] < 180000
        assert row.get("favorite", False) == favorite and row["displayTitle"] == FILENAME
        assert re.fullmatch(r"[0-9a-f]{64}", row["media"]["item"])
        require_unchanged(before, after, {pid})
        assert len(after) == index + 1
        seen[pid] = row
        print("PASS isolated real local playback " + name, flush=True)
    assert len({json.dumps(row["media"], sort_keys=True) for row in seen.values()}) == 1

    target = created[NAMES[1]]
    select(NAMES[1], target)
    before = stable_read()
    tap("Yeniden adlandır")
    edit_name("CinemaRenamed", NAMES[1])
    tap("Kaydet")
    updated = h["expect_state"](lambda s: any(p["id"] == target and p["name"] == "CinemaRenamed"
                                                for p in s["profiles"]), "rename exact profile")
    expected = copy.deepcopy(before)
    next(p for p in expected["profiles"] if p["id"] == target)["name"] = "CinemaRenamed"
    assert updated == expected
    show("Seçili: CinemaRenamed")
    tap("Profil simgesini değiştir")
    tap("Altın", scroll=False)
    expected = copy.deepcopy(updated)
    next(p for p in expected["profiles"] if p["id"] == target)["avatar"] = "gold"
    h["expect_state"](lambda s: s == expected, "avatar changes only target profile")
    print("PASS rename and avatar preserve all five identities and playback records", flush=True)
    adb("shell", "am", "force-stop", PACKAGE)
    h["launch"]()
    h["expect_state"](lambda s: s == expected, "restart exact five-profile state")
    show("Seçili: CinemaRenamed")
    show("Favoriler: 0 · İzleme kayıtları: 1")
    print("PASS five profiles and all viewing records persist across restart", flush=True)

    tap("Profili sil")
    tap("Profili sil", scroll=False)
    remaining = h["expect_state"](lambda s: len(s["profiles"]) == 4 and
                                 all(p["id"] != target for p in s["profiles"]), "confirmed deletion")
    assert remaining["profiles"] == [p for p in expected["profiles"] if p["id"] != target]
    assert records(remaining) == {k: v for k, v in seen.items() if k != target}
    assert remaining["activeId"] in {p["id"] for p in remaining["profiles"]}
    print("PASS deletion preserves other four profiles and their records", flush=True)
    report.write_text(json.dumps({"created_profiles": 5, "same_media_records": 5,
        "renamed_and_avatar_edited": True, "restart_preserved": True,
        "remaining_profiles": 4, "remaining_records": 4,
        "favorite_pattern": [True, False, True, False, True]}, indent=2) + "\n")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--self-test", action="store_true")
    p.add_argument("--helper", type=Path)
    p.add_argument("--video", type=Path)
    p.add_argument("--report", type=Path)
    args = p.parse_args()
    if args.self_test:
        self_test()
    else:
        assert args.helper and args.video and args.report
        scenario(args.helper, args.video, args.report)


if __name__ == "__main__":
    main()
