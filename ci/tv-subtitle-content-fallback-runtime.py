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


def component_names(output):
    # cmd package --brief prints an indented component; normalize short classes.
    components = []
    for package, cls in re.findall(r"(?m)^\s*([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)\s*$", output):
        components.append(f"{package}/{package + cls if cls.startswith('.') else cls}")
    return components


def picker_snapshot(action, openable, label):
    category = " -c android.intent.category.OPENABLE" if openable else ""
    suffix = f' --brief --query-flags 65536 -a android.intent.action.{action}{category} -t "*/*"'
    phase = "-preflight" if "--preflight" in sys.argv else ""
    results = {}
    for command in ("resolve-activity", "query-activities"):
        output = adb("shell", "cmd package " + command + suffix).stdout.strip()
        (E / f"{label}-{command}{phase}.txt").write_text(output + "\n")
        names = component_names(output)
        if not names and not re.search(r"No activit(?:y|ies) found", output, re.I):
            raise RuntimeError(f"Unexpected {command} result: {output}")
        results[command] = names
    return results


def unavailable_handler():
    # AndroidX OpenDocument uses the wildcard type without OPENABLE.
    # Shell visibility is not app visibility: the installed UI is decisive.
    result = picker_snapshot("OPEN_DOCUMENT", False, "document-handler")
    names = result["resolve-activity"] + result["query-activities"]
    if any(not (name.startswith("com.android.tv.frameworkpackagestubs/") and
                name.split(".")[-1] == "Stubs$DocumentsStub") for name in names):
        raise RuntimeError(f"Image has an unexpected document candidate: {result}")
    return "known_stub" if names else "absent"


def owned_dialog(root):
    return bool(h["own_label"](root, TITLE) and h["own_label"](root, LOAD))


FIXTURE = "dev.erkvision.ci.subtitlefixture"
FILE = "erkvision-tv-fixture.srt"

PHOTO_COMPONENTS = {
    "com.google.android.photopicker/com.android.photopicker.PhotopickerGetContentActivity",
    "com.google.android.providers.media.module/com.android.providers.media.photopicker.PhotoPickerGetContentActivity",
}
FRAMEWORK_STUBS = {
    "com.android.tv.frameworkpackagestubs/com.android.tv.frameworkpackagestubs.Stubs$DocumentsStub",
    "com.android.tv.frameworkpackagestubs/com.android.tv.frameworkpackagestubs.Stubs$MediaStub",
}
INELIGIBLE_CONTENT = PHOTO_COMPONENTS | FRAMEWORK_STUBS
FIXTURE_COMPONENT = FIXTURE + "/" + FIXTURE + ".PickSubtitle"


def picker_system_state():
    disabled = adb("shell", "pm", "list", "packages", "-d", "--user", "0").stdout.splitlines()
    photo_packages = {"package:" + name.split("/")[0] for name in PHOTO_COMPONENTS}
    if photo_packages.intersection(disabled):
        raise RuntimeError("Photo picker packages must not be disabled for this scenario")
    phase = "-preflight" if "--preflight" in sys.argv else ""
    (E / f"photo-picker-disabled{phase}.txt").write_text("none\n")


def fixture_handler():
    # Do not require the fixture to be the default, or mutate system packages.
    # Require an actual queried fixture and no unexpected competing file handler.
    picker_system_state()
    result = picker_snapshot("GET_CONTENT", True, "content-handler")
    preferred = result["resolve-activity"]
    candidates = result["query-activities"]
    eligible = [name for name in candidates if name not in INELIGIBLE_CONTENT]
    if len(preferred) != 1 or preferred[0] not in INELIGIBLE_CONTENT | {FIXTURE_COMPONENT}:
        raise RuntimeError(f"Unexpected default content handler: {result}")
    if eligible != [FIXTURE_COMPONENT]:
        raise RuntimeError(f"Expected one eligible synthetic document candidate: {result}")
    return preferred[0]


def fixture_focus(root):
    if root is None:
        return None
    focused = [n for n in root.iter("node") if n.get("focused") == "true" and
               n.get("package") == FIXTURE and n.get("class") == "android.widget.Button" and
               (n.get("text") or "").casefold() == "select synthetic subtitle" and
               n.get("clickable") == "true" and n.get("enabled") == "true"]
    return root if len(focused) == 1 else None

def run():
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
    assert "feature:android.software.leanback" in adb("shell", "pm", "list", "features").stdout
    handler = unavailable_handler()
    default_handler = fixture_handler()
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
    result = {"handler": handler, "default_content_handler": default_handler,
              "queried_fixture": FIXTURE_COMPONENT, "system_photo_pickers_disabled": False,
              "external_picker_dpad": True, "provider_read": True,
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
        if adb("shell", "am", "get-current-user").stdout.strip() != "0":
            raise RuntimeError("Expected disposable user 0")
        if "feature:android.software.leanback" not in adb("shell", "pm", "list", "features").stdout:
            raise RuntimeError("Expected TV emulator")
        if adb("shell", "pm", "path", PACKAGE, check=False).stdout.strip():
            raise RuntimeError("Product must not be installed before preflight")
        fixture_handler()
    else:
        assert not sys.argv[1:]
        run()
