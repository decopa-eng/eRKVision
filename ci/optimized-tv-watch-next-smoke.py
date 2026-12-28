"""Installed optimized TV: synthetic Watch Next intent account boundary, not TvProvider scheduling."""
import json
import os
from pathlib import Path
import re
import runpy
import time
import uuid
import xml.etree.ElementTree as ET

assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
h = runpy.run_path(str(Path(__file__).with_name("jellyfin-tv-smoke.py")), run_name="watch_next_helpers")
adb, tree, until, select, enter = (h[k] for k in ("adb", "tree", "until", "select", "enter"))
PACKAGE = h["PACKAGE"]
assert PACKAGE == "com.decopa.erkvision"
ACTIVITY = PACKAGE + "/dev.jdtech.jellyfin.MainActivity"
ACTION = "nl.midasvo.findroid.ce.action.WATCH_NEXT_PLAY"
evidence = Path("evidence")

def owned_action_focused(root, title):
    """Require one owned, enabled, clickable, non-editable focused action."""
    if root is None:
        return False
    focused = [n for n in root.iter("node") if n.get("focused") == "true"]
    if len(focused) != 1:
        return False
    n = focused[0]
    return (n.get("package") == PACKAGE and n.get("enabled") == "true"
            and n.get("clickable") == "true" and n.get("class") != "android.widget.EditText"
            and any(c.get("package") == PACKAGE and c.get("class") != "android.widget.EditText"
                    and title in (c.get("text"), c.get("content-desc")) for c in n.iter("node")))



def select_household_server(tree, focus, key, report=True):
    # The server action is below the initial viewport of the scrollable hub.
    # Traverse first; waiting for its label before moving deadlocks on TV.
    label = "Jellyfin modunu aç"
    root = tree()
    assert root is not None and any(n.get("package") == PACKAGE and
        n.get("text") == "Aile profilleri" for n in root.iter("node")), "not the owned household hub"
    focus(label)
    assert owned_action_focused(tree(), label), "server action not uniquely focused"
    key(23)
    if report:
        print("UI action: owned household server route", flush=True)


def launch(item, user, server):
    args = ["shell", "am", "start", "-n", ACTIVITY, "-a", ACTION, "-f", "0x10008000",
            "--es", "watch_next_item_id", item, "--es", "watch_next_item_type", "MOVIE",
            "--es", "watch_next_user_id", user]
    if server is not None:
        args += ["--es", "watch_next_server_id", server]
    result = adb(*args, timeout=45)
    assert not re.search(r"(?im)^\s*(?:Error|Exception):", result.stdout + result.stderr)

def run():
    peer = h["peer_type"](h["USERNAME"], "erkvision-watch-next-runtime-peer")
    observer = h["phone"]["api_observer"]()
    info = peer.request("GET", "/System/Info/Public")
    server = info["Id"]
    assert isinstance(server, str) and re.fullmatch(r"[A-Za-z0-9_-]+", server)
    item = peer.catalog()
    raw_item, raw_user = item["Id"], peer.uid
    item_id, user = str(uuid.UUID(raw_item)), str(uuid.UUID(raw_user))
    foreign = "erkvision-foreign-synthetic-server"
    assert foreign != server
    target = 1_200_000_000
    assert item["RunTimeTicks"] > 2 * target
    assert peer.state(raw_item) == (0, False, False)
    peer.write(raw_item, PlaybackPositionTicks=target, Played=False)
    assert peer.state(raw_item) == (target, False, False)
    h["tv"]["launch_tv"]()
    select_household_server(lambda: until(tree, "owned household hierarchy"), h["focus"], h["key"])
    select(("Continue", "Devam et"))
    route = select(("Not now", "Şimdi değil", "Add server", "Sunucu ekle"))
    if route in ("Not now", "Şimdi değil"):
        select(("Add server", "Sunucu ekle"))
    enter(("Server address", "Sunucu adresi"), "http://10.0.2.2:8096")
    select(("Connect", "Bağlan"))
    select(("Add user", "Kullanıcı ekle"))
    enter(("Username", "Kullanıcı adı"), h["USERNAME"])
    select(("Login", "Giriş yap"))
    until(lambda: h["catalog_drawer_state"](tree()), "authenticated synthetic TV home", seconds=90)

    def active_playback():
        return [row for row in observer("/Sessions") if row.get("UserId") == raw_user
                and (row.get("NowPlayingItem") or {}).get("Id") == raw_item]

    def assert_no_playback(label, server_id):
        assert not active_playback()
        adb("shell", "am", "force-stop", PACKAGE)
        launch(item_id, user, server_id)
        # On a cold start only a valid account link may bypass HouseholdStartGate.
        # A rejected link must open the normal household screen, not silently enter Jellyfin.
        def household():
            root = tree()
            return root if h["tv"]["own_household"](root) else None
        root = until(household, "normal household screen after " + label, seconds=90)
        (evidence / (label + "-household.xml")).write_bytes(ET.tostring(root, encoding="utf-8"))
        def no_playback():
            assert not active_playback(), label
            dump = adb("shell", "dumpsys", "media_session").stdout
            assert not h["has_playing_owned_session"](dump), label
            assert not h["player_view"](), label
        no_playback()
        # Enter the already configured server normally. Prove the account is still usable
        # and the rejected link has not been retained for deferred playback.
        select_household_server(lambda: until(tree, "owned household hierarchy"), h["focus"], h["key"])
        root = until(lambda: (lambda x: x if h["catalog_drawer_state"](x) else None)(tree()),
                     "authenticated home after ordinary server selection " + label, seconds=90)
        (evidence / (label + "-home.xml")).write_bytes(ET.tostring(root, encoding="utf-8"))
        for _ in range(5):
            no_playback()
            time.sleep(1)
        assert peer.state(raw_item) == (target, False, False)
        print("PASS " + label + " intent rejected", flush=True)

    assert_no_playback("legacy", None)
    assert_no_playback("foreign-server", foreign)
    adb("shell", "am", "force-stop", PACKAGE)
    launch(item_id, user, server)
    def playing():
        rows = [row for row in active_playback() if not (row.get("PlayState") or {}).get("IsPaused", True)]
        if len(rows) != 1:
            return None
        pos = (rows[0].get("PlayState") or {}).get("PositionTicks", 0)
        return (rows[0]["Id"], pos) if pos > 0 else None
    first = until(playing, "current account Watch Next intent server playback", seconds=90)
    assert target - 50_000_000 <= first[1] <= target + 250_000_000, (first[1], target)
    until(h["playing_media_session"], "actual optimized TV media session playing", seconds=45)
    def advanced():
        current = playing()
        return current if current and current[0] == first[0] and current[1] >= first[1] + 30_000_000 else None
    last = until(advanced, "same item playback advances", seconds=90)
    print("PASS current account intent resumes and advances actual playback", flush=True)
    report = dict(legacy_rejected=True, foreign_server_rejected=True, current_account_resumed=True,
                  checkpoint_ticks=target, first_ticks=first[1], last_ticks=last[1],
                  scope="synthetic installed intent path only; not TvProvider publication or offline cleanup")
    (evidence / "watch-next-runtime.json").write_text(json.dumps(report, indent=2) + "\n")

if __name__ == "__main__":
    run()
