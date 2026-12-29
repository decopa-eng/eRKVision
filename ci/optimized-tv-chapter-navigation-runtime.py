"""Installed TV chapter selection, using only the disposable chapter-bearing Jellyfin library."""
import json
import os
from pathlib import Path
import runpy
import sys
import urllib.parse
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
SERIES = ("Chapters Show", "Chapters Show (2025)")
CHAPTERS = (("Opening", 0), ("Part One", 600_000_000),
            ("Part Two", 1_800_000_000), ("Credits", 3_000_000_000))
TARGET = CHAPTERS[2][1]
TITLE = ("Chapters",)


def save(name, data):
    (E / name).write_text(json.dumps(data, indent=2) + "\n")


def snapshot(name, root):
    (E / name).write_bytes(ET.tostring(root, encoding="utf-8"))


def catalog(peer):
    query = urllib.parse.urlencode({"userId": peer.uid, "recursive": "true",
        "includeItemTypes": "Episode", "fields": "Chapters"})
    rows = peer.request("GET", "/Items?" + query)["Items"]
    if len(rows) != 2 or any(row.get("SeriesName") not in SERIES or
                             row.get("ParentIndexNumber") != 1 for row in rows):
        return None
    if {row.get("IndexNumber") for row in rows} != {1, 2}:
        return None
    for row in rows:
        chapters = tuple((c.get("Name"), c.get("StartPositionTicks")) for c in row.get("Chapters") or [])
        if chapters != CHAPTERS or not 3_590_000_000 <= row.get("RunTimeTicks", 0) <= 3_610_000_000:
            return None
    return sorted(rows, key=lambda row: row["IndexNumber"])


def fixture():
    peer = h["peer_type"](h["USERNAME"], "erkvision-tv-chapter-observer-ci")
    rows = until(lambda: catalog(peer), "exact two synthetic episodes and four real chapters", seconds=120)
    assert all(peer.state(row["Id"]) == (0, False, False) for row in rows)
    save("chapter-catalog.json", [{"id": row["Id"], "episode": row["IndexNumber"],
         "series": row["SeriesName"], "runtime_ticks": row["RunTimeTicks"],
         "chapters": [{"name": c["Name"], "ticks": c["StartPositionTicks"]} for c in row["Chapters"]]}
         for row in rows])
    return peer, rows[0]


def owned_home(root):
    if h["own_label"](root, h["SEARCH_LABELS"]):
        return "open"
    if (h["own_label"](root, SERIES) and
        h["own_label"](root, ("Suggestions", "Öneriler", "Latest Shows", "Son Eklenen Diziler")) and
        not any(n.get("package") == PACKAGE and n.get("class") == "android.widget.EditText"
                for n in root.iter("node"))):
        return "closed"
    return None


def chapter_dialog(root):
    if root is None or not h["own_label"](root, TITLE):
        return None
    return root if all(h["own_label"](root, (name,)) for name, _ in CHAPTERS[:3]) else None


def run():
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
    assert "feature:android.software.leanback" in adb("shell", "pm", "list", "features").stdout
    peer, item = fixture()
    uid, item_id = peer.uid, item["Id"]
    observer = h["phone"]["api_observer"]()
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
    state = until(lambda: owned_home(tree()), "authenticated chapter catalog or drawer", seconds=90)
    if state == "closed":
        key(4)
        until(lambda: owned_home(tree()) == "open", "owned drawer opened", seconds=30)
    select(h["SEARCH_LABELS"])
    enter(("Search movies, shows, episodes…", "Filmleri, dizileri, bölümleri arayın…"), "Chapters Show")
    select(SERIES)
    select(("Play", "Oynat", "Play the media", "Medyayı oynat"))

    def session(paused):
        rows = [s for s in observer("/Sessions") if s.get("UserId") == uid
                and (s.get("NowPlayingItem") or {}).get("Id") == item_id
                and (s.get("PlayState") or {}).get("IsPaused") is paused]
        if len(rows) != 1:
            return None
        position = rows[0]["PlayState"].get("PositionTicks")
        return {"session": rows[0]["Id"], "item": item_id, "paused": paused, "ticks": position} if isinstance(position, int) else None

    initial = until(lambda: session(False), "actual episode one playback", seconds=90)
    until(h["playing_media_session"], "owned Android playing media session", seconds=45)
    key(127)
    paused = until(lambda: session(True), "same episode paused", seconds=30)
    assert paused["session"] == initial["session"] and 0 <= paused["ticks"] < 600_000_000
    save("chapter-session-before.json", paused)
    # UP reveals the controls without a seek when hidden. If already shown, use
    # the ordinary D-pad focus traversal, never a coordinate tap or injected seek.
    if not h["own_label"](tree(), TITLE):
        key(19)
    select(TITLE)
    opened = until(lambda: chapter_dialog(tree()), "owned chapter dialog with actual rows", seconds=30)
    snapshot("chapter-dialog-open.xml", opened)
    focus("Part Two")

    def focused_target():
        root = chapter_dialog(tree())
        if root is None:
            return None
        matches = [n for n in root.iter("node") if n.get("package") == PACKAGE
                   and n.get("focused") == "true" and n.get("enabled") != "false"
                   and any(c.get("package") == PACKAGE and "Part Two" in (c.get("text"), c.get("content-desc"))
                           for c in n.iter("node"))]
        return root if len(matches) == 1 else None

    chosen = until(focused_target, "owned focused Part Two row", seconds=30)
    snapshot("chapter-row-focused.xml", chosen)
    key(23)
    until(lambda: not chapter_dialog(tree()), "chapter dialog dismissed", seconds=30)

    def sought():
        row = session(True)
        return row if row and row["session"] == paused["session"] and abs(row["ticks"] - TARGET) <= 20_000_000 else None

    landed = until(sought, "same paused episode at 180 seconds", seconds=45)
    save("chapter-session-sought.json", landed)
    key(126)
    resumed = until(lambda: session(False), "same episode resumes", seconds=45)
    assert resumed["session"] == paused["session"] and TARGET - 20_000_000 <= resumed["ticks"] <= TARGET + 150_000_000
    def advanced():
        row = session(False)
        return row if row and row["session"] == paused["session"] and row["ticks"] >= resumed["ticks"] + 30_000_000 else None
    last = until(advanced, "same episode playback advances", seconds=90)
    save("chapter-session-resumed.json", {"resumed": resumed, "last": last})
    save("tv-chapter-navigation.json", {"chapter": "Part Two", "target_ticks": TARGET,
         "before_ticks": paused["ticks"], "landed_ticks": landed["ticks"], "same_item": True,
         "same_session": True, "dpad_selection": True, "advance_ticks": last["ticks"] - resumed["ticks"],
         "scope": "Installed TV controlled chapter selection and same episode playback; not changing duration, all D-pad paths, phone or physical acceptance."})
    print("PASS actual TV chapter D-pad selection and same episode progression", flush=True)


if __name__ == "__main__":
    if sys.argv[1:] == ["--preflight"]:
        fixture()
        print("PASS chapter-only server metadata preflight", flush=True)
    else:
        assert not sys.argv[1:]
        run()
