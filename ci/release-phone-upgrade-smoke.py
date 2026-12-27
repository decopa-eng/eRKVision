"""UI-only signed release continuity on a fresh disposable CI emulator."""
import argparse
import json
import os
from pathlib import Path
import re
import runpy

PACKAGE = "com.decopa.erkvision"
TITLE = "erkvision-upgrade-fixture.mp4"
COUNT = "Favoriler: 1 · İzleme kayıtları: 1"
EMPTY = "Favoriler: 0 · İzleme kayıtları: 0"

def main():
    p = argparse.ArgumentParser()
    p.add_argument("stage", choices=("before", "after"))
    p.add_argument("--helper", type=Path, required=True)
    p.add_argument("--video", type=Path, required=True)
    p.add_argument("--record", type=Path, required=True)
    args = p.parse_args()
    assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    # The existing debug helper is copied with only its package constant changed.
    h = runpy.run_path(str(args.helper))
    assert h["PACKAGE"] == PACKAGE
    adb, until, tree, tap = (h[k] for k in ("adb", "until", "tree", "tap"))
    reveal, own, launch = (h[k] for k in ("reveal_household_text", "own_visible_text", "launch"))
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.build.version.sdk").stdout.strip() == "35"
    def show(label):
        reveal(label, "app-owned " + label)
    def wait(label):
        until(lambda: own(tree(), label), "app-owned " + label, seconds=45)
    def records():
        tap("Video kayıtlarını göster")
        show(TITLE)
        def read():
            root = tree()
            if root is None:
                return None
            values = [n.get("text", "") for n in root.iter("node")
                      if n.get("package") == PACKAGE and h["center"](n.get("bounds", ""))]
            matches = [v for v in values if re.fullmatch(r"Kaldığı yer: (?:\d+:)?\d{2}:\d{2}", v)]
            if len(matches) == 1 and TITLE in values and "Favori" in values:
                return matches[0]
            return None
        return until(read, "one visible favorite with saved position")
    def seconds(label):
        parts = list(map(int, label.split(": ",1)[1].split(":")))
        result = 0
        for part in parts:
            result = result * 60 + part
        return result
    launch()
    if args.stage == "before":
        assert not args.record.exists()
        for name in ("UpgradeOne", "UpgradeTwo"):
            h["enter_profile_name"](name)
            tap("Profil ekle")
            # The newly added profile need not become selected.
            for label in (name, "Seçili: " + name):
                root = tree()
                if own(root, label):
                    break
            else:
                until(lambda: own(tree(), name) or own(tree(), "Seçili: " + name),
                      "created profile " + name)
        # Explicitly select the first profile, and preserve the second as a control.
        root = tree()
        if not own(root, "Seçili: UpgradeOne"):
            tap("UpgradeOne")
        show("Seçili: UpgradeOne")
        show(EMPTY)
        remote = "/sdcard/Download/" + TITLE
        adb("shell", "mkdir", "-p", "/sdcard/Download")
        adb("push", str(args.video), remote, timeout=60)
        adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
            "-d", "file://" + remote, check=False)
        h["choose_video"](TITLE)
        wait("İlk görüntü alındı · Video boyutu: 640 × 360")
        tap("Favorilere ekle", scroll=False)
        wait("Favorilerden çıkar")
        tap("Bu videonun erişimini hatırla", scroll=False)
        wait("Bu profil için yeniden oynatma erişimi kaydedildi.")
        tap("Kapat ve konumu kaydet", scroll=False)
        show(COUNT)
        position = records()
        assert seconds(position) > 0
        args.record.write_text(json.dumps({"position": position, "profile": "UpgradeOne",
            "title": TITLE, "favorite": True}, indent=2)+"\n")
        print("PASS release baseline profile, favorite, position and opt-in", flush=True)
        adb("shell", "am", "force-stop", PACKAGE)
    else:
        before = json.loads(args.record.read_text())
        show("Seçili: UpgradeOne")
        show("UpgradeTwo")
        show(COUNT)
        position = records()
        assert position == before["position"], (position, before)
        tap("Yeniden oynat")
        wait("Kapat ve konumu kaydet")
        wait("İlk görüntü alındı · Video boyutu: 640 × 360")
        wait("Favorilerden çıkar")
        # A successful first-frame after direct reopen establishes usable retained access.
        tap("Kapat ve konumu kaydet", scroll=False)
        show(COUNT)
        tap("UpgradeTwo")
        show("Seçili: UpgradeTwo")
        show(EMPTY)
        tap("UpgradeOne")
        show("Seçili: UpgradeOne")
        show(COUNT)
        print("PASS same-signer update preserves selected profile, favorite, position, usable grant and isolated second profile", flush=True)
        args.record.with_name("ui-after.json").write_text(json.dumps({"profile": "UpgradeOne",
            "saved_position": position, "title": TITLE, "favorite": True,
            "direct_reopen_first_frame": True, "second_profile_empty": True}, indent=2)+"\n")

if __name__ == "__main__":
    main()
