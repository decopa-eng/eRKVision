"""Installed optimized TV: actual readable provider rows and server-unreachable privacy setting."""
import base64
import json
import subprocess
import urllib.error
import urllib.request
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
    info = peer.request("GET", "/System/Info/Public")
    server = info["Id"]
    assert isinstance(server, str) and re.fullmatch(r"[A-Za-z0-9_-]+", server)
    item = peer.catalog()
    raw_item, raw_user = item["Id"], peer.uid
    item_id, user = str(uuid.UUID(raw_item)), str(uuid.UUID(raw_user))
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

    def rows():
        result = adb("shell", "am", "instrument", "-w", "dev.erkvision.ci.watchnextreader/.ReadRows", timeout=30)
        output = result.stdout + result.stderr
        match = re.findall(r"(?m)^INSTRUMENTATION_RESULT: rows_b64=([A-Za-z0-9+/=]+)\s*$", output)
        assert len(match) == 1 and re.search(r"(?m)^INSTRUMENTATION_CODE: -1\s*$", output), output
        data = json.loads(base64.b64decode(match[0], validate=True))
        assert isinstance(data, list) and all(r["package"] == PACKAGE for r in data)
        return data

    def same_item(row):
        return str(row.get("item", "")).replace("-", "").lower() == raw_item.replace("-", "").lower()

    def published():
        data = rows()
        candidates = [r for r in data if same_item(r)]
        return data if len(candidates) == 1 and candidates[0]["position_ms"] == target // 10_000 and candidates[0]["searchable"] == 1 else None

    def record(label, data):
        (evidence / (label + ".json")).write_text(json.dumps(data, indent=2) + "\n")

    first = until(published, "actual independent provider observation of seeded resume row", seconds=180)
    record("provider-before", first)
    print("PASS actual provider publication", flush=True)

    state = until(lambda: h["catalog_drawer_state"](tree()), "owned home or drawer")
    if state == "closed-home":
        h["key"](4)
        until(lambda: h["catalog_drawer_state"](tree()) == "open", "drawer expanded", seconds=30)
    language = select(("Settings", "Ayarlar"))
    select(("Interface", "Arayüz"))
    label = "Ana ekranda izlemeye devam et" if language == "Ayarlar" else "Continue watching on the home screen"
    h["focus"](label)
    root = until(tree, "focused Watch Next setting")
    assert owned_action_focused(root, label), "Watch Next switch not uniquely focused"
    (evidence / "setting-before.xml").write_bytes(ET.tostring(root, encoding="utf-8"))

    # Only the isolated fixture server is stopped. Device network remains enabled.
    server_name = os.environ["EPHYRA_TEST_SERVER_NAME"]
    assert server_name == "erkvision-contract-jellyfin"
    subprocess.run(["docker", "stop", "-t", "5", server_name], check=True, timeout=25)
    def server_unreachable():
        running = subprocess.check_output(
            ["docker", "inspect", "-f", "{{.State.Running}}", server_name],
            text=True, timeout=10,
        ).strip()
        if running != "false":
            return False
        try:
            with urllib.request.urlopen("http://127.0.0.1:8096/System/Info/Public", timeout=2):
                return False
        except urllib.error.HTTPError:
            # An HTTP response is not evidence of a disconnected server.
            return False
        except OSError:
            return True
    until(server_unreachable, "synthetic server stopped", seconds=20)
    still = published()
    assert still is not None, "provider row must exist immediately before offline disable"
    record("provider-offline-before", still)
    assert owned_action_focused(until(tree, "Watch Next setting while server unreachable"), label)
    h["key"](23)
    def cleared():
        data = rows()
        return {"rows": data} if not data else None
    empty = until(cleared, "real provider listing cleared after setting disabled", seconds=180)
    record("provider-after-disable", empty["rows"])
    (evidence / "setting-disabled.xml").write_bytes(ET.tostring(until(tree, "disabled setting screen"), encoding="utf-8"))
    assert server_unreachable()
    print("PASS actual readable rows cleared with server unreachable", flush=True)

    subprocess.run(["docker", "start", server_name], check=True, timeout=30)

    def restarted_checkpoint():
        # A successful TCP connection or a running container is not API readiness.
        # Retry only transient startup/transport errors; a wrong identity, a changed
        # checkpoint or an authorization error must fail immediately.
        try:
            info = peer.request("GET", "/System/Info/Public")
            assert info["Id"] == server, "restarted fixture identity changed"
            if info.get("StartupWizardCompleted") is not True:
                return None
            checkpoint = peer.state(raw_item)
        except urllib.error.HTTPError as error:
            if error.code in (502, 503, 504):
                return None
            raise
        except (OSError, TimeoutError):
            return None
        assert checkpoint == (target, False, False), checkpoint
        return {"same_server": True, "authenticated_checkpoint_ticks": checkpoint[0],
                "favorite": checkpoint[1], "played": checkpoint[2]}

    ready = until(restarted_checkpoint, "restarted fixture authenticated API and unchanged checkpoint", seconds=90)
    record("server-restart-ready", ready)
    h["focus"](label)
    assert owned_action_focused(until(tree, "focused Watch Next setting before re-enable"), label)
    h["key"](23)
    final = until(published, "provider republishes after re-enable", seconds=180)
    record("provider-after-enable", final)
    (evidence / "setting-enabled.xml").write_bytes(ET.tostring(until(tree, "enabled setting screen"), encoding="utf-8"))
    assert peer.state(raw_item) == (target, False, False)
    print("PASS actual provider republishes after re-enable", flush=True)
    record("watch-next-provider-runtime", {"published": True, "cleared_server_unreachable": True,
        "republished": True, "target_position_ms": target // 10_000,
        "scope": "independent permitted searchable listing rows; server unreachable, not disconnected OS network; no physical launcher rendering"})

if __name__ == "__main__":
    run()
