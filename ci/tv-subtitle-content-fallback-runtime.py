"""Installed TV: actual GET_CONTENT fallback with a single synthetic granted document."""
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


FIXTURE = "dev.erkvision.ci.subtitlefixture"
FILE = "erkvision-tv-fixture.srt"

PHOTO_COMPONENT = "com.google.android.photopicker/com.android.photopicker.PhotopickerGetContentActivity"

def resolve_content():
    return adb("shell", 'cmd package resolve-activity --brief --query-flags 65536 -a android.intent.action.GET_CONTENT -c android.intent.category.OPENABLE -t "*/*"').stdout.strip()

def isolate_competing_picker():
    # Only on the new disposable CI emulator, before installing the product.
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
    assert adb("shell", "am", "get-current-user").stdout.strip() == "0"
    assert "feature:android.software.leanback" in adb("shell", "pm", "list", "features").stdout
    assert not adb("shell", "pm", "path", PACKAGE, check=False).stdout.strip()
    before = resolve_content()
    (E / "content-handler-original.txt").write_text(before + "\n")
    components = re.findall(r"(?m)^([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)$", before)
    if components == [PHOTO_COMPONENT]:
        result = adb("shell", "pm", "disable-user", "--user", "0", "com.google.android.photopicker")
        (E / "fixture-isolation.txt").write_text(result.stdout + result.stderr)
        assert "package:com.google.android.photopicker" in adb("shell", "pm", "list", "packages", "-d", "--user", "0").stdout.splitlines()
    else:
        assert len(components) == 1 and components[0].startswith(FIXTURE + "/"), before
        (E / "fixture-isolation.txt").write_text("No competing picker modification needed\n")
    fixture_handler()

def fixture_handler():
    output = resolve_content()
    (E / "content-handler.txt").write_text(output + "\n")
    components = re.findall(r"(?m)^([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)$", output)
    assert len(components) == 1 and components[0][0] == FIXTURE and components[0][1].endswith(".PickSubtitle"), output

def fixture_focus(root):
    if root is None:
        return None
    focused = [n for n in root.iter("node") if n.get("focused") == "true" and
               n.get("package") == FIXTURE and n.get("text") == "Select synthetic subtitle" and
               n.get("clickable") == "true" and n.get("enabled") == "true"]
    return root if len(focused) == 1 else None

def run():
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
    assert "feature:android.software.leanback" in adb("shell", "pm", "list", "features").stdout
    handler = unavailable_handler()
    fixture_handler()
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

    before = until(focused_dialog, "owned focused subtitle load action")
    (E / "subtitle-before.xml").write_bytes(ET.tostring(before, encoding="utf-8"))
    key(23)
    picked = until(lambda: fixture_focus(tree()), "actual focused external GET_CONTENT picker", seconds=30)
    (E / "picker-focused.xml").write_bytes(ET.tostring(picked, encoding="utf-8"))
    key(23)
    def read_evidence():
        output = adb("logcat", "-d", "-s", "ERKSubtitleFixture:I", "*:S").stdout
        return output if "READ_OPEN_OK" in output else None
    reads = until(read_evidence, "actual private content provider read", seconds=45)
    (E / "provider-read.txt").write_text(reads)
    def returned_to_product():
        root = tree()
        return root if root is not None and any(n.get("package") == PACKAGE for n in root.iter("node")) and not fixture_focus(root) else None
    until(returned_to_product, "picker returned to product", seconds=30)
    key(175)
    def track_visible():
        root = tree()
        if not owned_dialog(root):
            return None
        return root if any(n.get("package") == PACKAGE and FILE in (n.get("text") or "") for n in root.iter("node")) else None
    imported = until(track_visible, "actual imported TV subtitle track", seconds=45)
    (E / "subtitle-import.xml").write_bytes(ET.tostring(imported, encoding="utf-8"))
    current = session(True)
    assert current and current["Id"] == paused["Id"]
    key(4)
    until(lambda: not owned_dialog(tree()), "subtitle dialog dismissed", seconds=30)
    key(126)
    resumed = until(lambda: session(False), "same TV item resumed after import", seconds=45)
    assert resumed["Id"] == paused["Id"]
    last = until(lambda: advance_from(resumed), "TV playback advances after import", seconds=90)
    result = {"handler": handler, "external_picker_dpad": True, "provider_read": True,
              "track": FILE, "same_paused_session": True,
              "advance_ticks": last["PlayState"]["PositionTicks"] - resumed["PlayState"]["PositionTicks"],
              "scope": "Actual GET_CONTENT launch, D-pad selection, granted private provider read, visible track and same session progression; not rendered cue pixels or vendor picker acceptance."}
    (E / "tv-subtitle-content-fallback.json").write_text(json.dumps(result, indent=2) + "\n")
    print("PASS actual TV GET_CONTENT subtitle import and same playback", flush=True)

if __name__ == "__main__":
    if sys.argv[1:] == ["--preflight"]:
        assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
        assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
        unavailable_handler()
        isolate_competing_picker()
    else:
        assert not sys.argv[1:]
        run()
