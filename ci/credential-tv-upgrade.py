"""Retain a synthetic Jellyfin account across an optimized TV update.

Uses existing app-owned D-pad navigation only. The caller installs and verifies
both APKs; this helper never clears application data, changes a credential
after update, reads private storage or uses root.
"""
import argparse
import json
import os
from pathlib import Path
import runpy
import time

assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
root = Path(__file__).parent
helpers = runpy.run_path(str(root / "optimized-tv-watch-next-provider-smoke.py"), run_name="credential_tv_helpers")
h = helpers["h"]
adb, tree, until, select, enter, key = (h[k] for k in ("adb", "tree", "until", "select", "enter", "key"))
PACKAGE = h["PACKAGE"]
assert PACKAGE == "com.decopa.erkvision"
E = Path("evidence")
probe = runpy.run_path(str(root / "credential-startup-probe.py"), run_name="startup_probe")


def run(stage):
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.build.version.sdk").stdout.strip() == "36"
    assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
    assert "feature:android.software.leanback" in adb("shell", "pm", "list", "features").stdout
    observer = h["phone"]["api_observer"]()
    users = [u for u in observer("/Users") if u["Name"] == h["USERNAME"]]
    assert len(users) == 1 and not users[0]["Policy"]["IsAdministrator"]
    uid = users[0]["Id"]
    items = [i for i in observer("/Items?recursive=true&includeItemTypes=Movie&searchTerm=Long%20Movie")["Items"]
             if i["Name"] == h["TITLE"]]
    assert len(items) == 1 and items[0]["RunTimeTicks"] > 2_400_000_000
    item = items[0]["Id"]

    def active():
        return [s for s in observer("/Sessions") if s.get("UserId") == uid
                and (s.get("NowPlayingItem") or {}).get("Id") == item]

    def playing():
        rows = [s for s in active() if not (s.get("PlayState") or {}).get("IsPaused", True)]
        if len(rows) != 1:
            return None
        row = rows[0]
        if not row.get("DeviceId") or not row.get("Id"):
            return None
        return row["Id"], row["DeviceId"], (row.get("PlayState") or {}).get("PositionTicks", 0)

    if stage == "after":
        old = json.loads((E / "before.json").read_text())
        assert old["user_id"] == uid and old["item_id"] == item
    else:
        assert not (E / "before.json").exists()
    started = time.monotonic_ns()
    h["tv"]["launch_tv"]()
    household_ms = (time.monotonic_ns() - started) // 1_000_000
    helpers["select_household_server"](lambda: until(tree, "owned household hierarchy"), h["focus"], key)
    if stage == "before":
        select(("Continue", "Devam et"))
        route = select(("Not now", "Şimdi değil", "Add server", "Sunucu ekle"))
        if route in ("Not now", "Şimdi değil"):
            select(("Add server", "Sunucu ekle"))
        enter(("Server address", "Sunucu adresi"), "http://10.0.2.2:8096")
        select(("Connect", "Bağlan"))
        select(("Add user", "Kullanıcı ekle"))
        enter(("Username", "Kullanıcı adı"), h["USERNAME"])
        select(("Login", "Giriş yap"))
    # After update there are deliberately no setup, add-server or login actions.
    h["open_search"]()
    enter(("Search movies, shows, episodes…", "Filmleri, dizileri, bölümleri arayın…"), "Long Movie")
    select((h["TITLE"],))
    actions = ("Play", "Oynat", "Resume", "Devam et", "Devam", "Sürdür", "Play the media", "Medyayı oynat")
    select(actions)
    first = until(playing, "actual authenticated TV playback", seconds=90)
    if stage == "after":
        assert first[1] == old["device_id"]
    until(h["playing_media_session"], "owned Android playing media session", seconds=45)

    def advanced():
        current = playing()
        return current if current and current[:2] == first[:2] and current[2] >= first[2] + 30_000_000 else None

    last = until(advanced, "same TV playback advances three seconds", seconds=90)
    assert h["playing_media_session"]()
    # Require normal exit and independent server stop before process restarts.
    def movie():
        ui = tree()
        return bool(h["own_label"](ui, (h["TITLE"],)) and h["own_label"](ui, actions))

    for _ in range(2):
        if movie() and not h["playing_media_session"]():
            break
        key(4)
    until(lambda: movie() and not h["playing_media_session"](), "normal TV return to movie", seconds=60)
    until(lambda: not active(), "server observes TV playback stop", seconds=60)
    report = {"user_id": uid, "item_id": item, "device_id": last[1], "advance_ticks": last[2] - first[2],
              "login_actions": stage == "before", "normal_playback_stop": True,
              "first_household_host_ms": household_ms}
    if stage == "after":
        report["same_device_user_item"] = True
    (E / (stage + ".json")).write_text(json.dumps(report, indent=2) + "\n")
    print("PASS " + ("TV baseline authenticated playback" if stage == "before" else
                     "TV updated app retained account and authenticated playback without login"), flush=True)

    # Separate measurement from the first migration launch and from playback
    # acceptance. Only household readiness is measured, not authenticated catalog.
    phase = "baseline" if stage == "before" else "successor"
    try:
        result = probe["measure"](adb, lambda: h["tv"]["own_household"](tree()), E, phase)
        assert len(result["samples"]) == 3
        status = {"stage": phase, "status": "MEASURED"}
    except Exception as exc:
        # Keep partial raw timing data; do not claim performance acceptance or
        # force a duplicate APK build solely because a timing probe failed.
        status = {"stage": phase, "status": "INCOMPLETE", "error_type": type(exc).__name__}
    finally:
        adb("shell", "am", "force-stop", PACKAGE)
    (E / (phase + "-startup-status.json")).write_text(json.dumps(status, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("stage", choices=("before", "after"))
    run(parser.parse_args().stage)
