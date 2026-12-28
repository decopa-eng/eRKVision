"""Installed TV: reject an independently resolved unavailable document handler via D-pad."""
import json
import os
from pathlib import Path
import re
import runpy
import sys
import xml.etree.ElementTree as ET

assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
helpers = runpy.run_path(str(Path(__file__).with_name("optimized-tv-watch-next-provider-smoke.py")),
                         run_name="provider_helpers")
h = helpers["h"]
adb, tree, until, select, enter, key, focus = (
    h[k] for k in ("adb", "tree", "until", "select", "enter", "key", "focus"))
PACKAGE = h["PACKAGE"]
assert PACKAGE == "com.decopa.erkvision"
E = Path("evidence")
LOAD = ("Load from device", "Cihazdan yükle")
TITLE = ("Select subtitle track", "Altyazı parçasını seç")


def unavailable_handler():
    # AndroidX OpenDocument sets ACTION_OPEN_DOCUMENT and wildcard type, not OPENABLE.
    # Mirror MATCH_DEFAULT_ONLY; shell visibility is still not app visibility.
    result = adb("shell", 'cmd package resolve-activity --brief --query-flags 65536 -a android.intent.action.OPEN_DOCUMENT -t "*/*"')
    output = result.stdout.strip()
    (E / ("document-handler-preflight.txt" if "--preflight" in sys.argv else "document-handler.txt")).write_text(output + "\n")
    if output == "No activity found":
        return "absent"
    components = re.findall(r"(?m)^([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)$", output)
    assert len(components) == 1, output
    package, cls = components[0]
    assert package == "com.android.tv.frameworkpackagestubs" and cls.split(".")[-1] == "Stubs$DocumentsStub", (
        "Image has a different handler; unavailable-picker scenario not applicable", output)
    return "known_stub"


def owned_dialog(root):
    return bool(h["own_label"](root, TITLE) and h["own_label"](root, LOAD))


def run():
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
    assert "feature:android.software.leanback" in adb("shell", "pm", "list", "features").stdout
    handler = unavailable_handler()
    peer = h["peer_type"](h["USERNAME"], "erkvision-tv-subtitle-picker-peer")
    item = peer.catalog()
    uid, item_id = peer.uid, item["Id"]
    observer = h["phone"]["api_observer"]()
    assert peer.state(item_id) == (0, False, False)
    h["tv"]["launch_tv"]()
    helpers["select_household_server"](lambda: until(tree, "owned household hierarchy"), focus, key)
    select(("Continue", "Devam et"))
    route = select(("Not now", "Şimdi değil", "Add server", "Sunucu ekle"))
    if route in ("Not now", "Şimdi değil"):
        select(("Add server", "Sunucu ekle"))
    enter(("Server address", "Sunucu adresi"), "http://10.0.2.2:8096")
    select(("Connect", "Bağlan"))
    select(("Add user", "Kullanıcı ekle"))
    enter(("Username", "Kullanıcı adı"), h["USERNAME"])
    select(("Login", "Giriş yap"))
    h["open_search"]()
    enter(("Search movies, shows, episodes…", "Filmleri, dizileri, bölümleri arayın…"), "Long Movie")
    select((h["TITLE"],))
    select(("Play", "Oynat", "Play the media", "Medyayı oynat"))

    def session(paused):
        rows = [s for s in observer("/Sessions") if s.get("UserId") == uid
                and (s.get("NowPlayingItem") or {}).get("Id") == item_id
                and (s.get("PlayState") or {}).get("IsPaused") is paused]
        return rows[0] if len(rows) == 1 else None

    initial = until(lambda: session(False), "actual TV server playback", seconds=90)
    until(h["playing_media_session"], "owned Android playing media session", seconds=45)
    def advance_from(row):
        now = session(False)
        if now and now["Id"] == row["Id"] and now["PlayState"]["PositionTicks"] >= row["PlayState"]["PositionTicks"] + 30_000_000:
            return now
    until(lambda: advance_from(initial), "initial TV playback advances", seconds=90)
    key(127)  # KEYCODE_MEDIA_PAUSE
    paused = until(lambda: session(True), "same TV item paused", seconds=30)
    assert paused["Id"] == initial["Id"]
    key(175)  # KEYCODE_CAPTIONS: actual TV key handler opens subtitle dialog.
    until(lambda: owned_dialog(tree()), "owned subtitle dialog", seconds=30)
    label = until(lambda: h["own_label"](tree(), LOAD), "owned Load from device")
    focus(label)

    def focused_dialog():
        root = tree()
        return root if owned_dialog(root) and helpers["owned_action_focused"](root, label) else None

    before = until(focused_dialog, "owned enabled subtitle load action")
    (E / "subtitle-before.xml").write_bytes(ET.tostring(before, encoding="utf-8"))
    for n in (1, 2):
        key(23)
        # Repeated real remote presses must leave the same dialog/action available.
        after = until(focused_dialog, "same subtitle action focused after rejection", seconds=20)
        (E / f"subtitle-after-{n}.xml").write_bytes(ET.tostring(after, encoding="utf-8"))
        current = session(True)
        assert current and current["Id"] == paused["Id"]
    # Return through ordinary Back and resume the actual same server item.
    key(4)
    until(lambda: not owned_dialog(tree()), "subtitle dialog dismissed", seconds=30)
    key(126)  # KEYCODE_MEDIA_PLAY
    resumed = until(lambda: session(False), "TV playback resumed", seconds=45)
    assert resumed["Id"] == paused["Id"]
    last = until(lambda: advance_from(resumed), "TV same session advances after rejection", seconds=90)
    delta = last["PlayState"]["PositionTicks"] - resumed["PlayState"]["PositionTicks"]
    result = {"handler": handler, "rejection_attempts": 2, "dialog_focus_retained": True,
              "same_paused_session": True, "advance_ticks": delta,
              "scope": "owned dialog and D-pad focus on unavailable-handler image, server progress; not toast capture, successful picker, cue rendering or physical TV"}
    (E / "tv-subtitle-picker-unavailable.json").write_text(json.dumps(result, indent=2) + "\n")
    print("PASS unavailable TV subtitle picker retains dialog focus and same playback", flush=True)


if __name__ == "__main__":
    if sys.argv[1:] == ["--preflight"]:
        assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
        assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
        assert "feature:android.software.leanback" in adb("shell", "pm", "list", "features").stdout
        print("PASS unavailable handler preflight:", unavailable_handler(), flush=True)
    else:
        assert not sys.argv[1:]
        run()
