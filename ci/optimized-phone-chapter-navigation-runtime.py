"""One installed Android-phone chapter-selection scenario on the chapter-only synthetic server."""
import json
import os
from pathlib import Path
import runpy
import sys
import urllib.parse
import time
import xml.etree.ElementTree as ET

assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
phone = runpy.run_path(str(Path(__file__).with_name("jellyfin-phone-smoke.py")), run_name="chapter_phone")
profile = runpy.run_path(str(Path(__file__).with_name("phone-profile-smoke.py")), run_name="chapter_profile")
adb, tree, until = (profile[k] for k in ("adb", "tree", "until"))
tap_any, edit, hide_ime = (phone[k] for k in ("tap_any", "edit", "hide_ime_if_visible"))
E = Path("evidence")
PACKAGE = "com.decopa.erkvision"
SERIES = ("Chapters Show", "Chapters Show (2025)")
NAMES = ("Opening", "Part One", "Part Two", "Credits")
TICKS = (0, 600_000_000, 1_800_000_000, 3_000_000_000)
TARGET = 1_800_000_000


def save(name, value):
    (E / name).write_text(json.dumps(value, indent=2) + "\n")


def snapshot(name, root):
    (E / name).write_bytes(ET.tostring(root, encoding="utf-8"))


def catalog(observer, user_id):
    query = urllib.parse.urlencode({"userId": user_id, "recursive": "true",
        "includeItemTypes": "Episode", "fields": "Chapters"})
    rows = observer("/Items?" + query)["Items"]
    rows = [row for row in rows if row.get("SeriesName") in SERIES]
    if len(rows) != 2 or {row.get("IndexNumber") for row in rows} != {1, 2}:
        return None
    for row in rows:
        got = tuple((c.get("Name"), c.get("StartPositionTicks")) for c in row.get("Chapters") or [])
        if got != tuple(zip(NAMES, TICKS)) or not 3_590_000_000 <= row.get("RunTimeTicks", 0) <= 3_610_000_000:
            return None
    return sorted(rows, key=lambda row: row["IndexNumber"])


def session(observer, uid, item_id, paused):
    matches = [s for s in observer("/Sessions") if s.get("UserId") == uid
               and (s.get("NowPlayingItem") or {}).get("Id") == item_id
               and (s.get("PlayState") or {}).get("IsPaused") is paused]
    if len(matches) != 1:
        return None
    state = matches[0].get("PlayState") or {}
    ticks = state.get("PositionTicks")
    return {"id": matches[0]["Id"], "item": item_id, "paused": paused, "ticks": ticks} if isinstance(ticks, int) else None


def player_foreground():
    dump = adb("shell", "dumpsys", "activity", "activities").stdout
    return any("PlayerActivity" in line and PACKAGE in line
               and ("mResumedActivity" in line or "topResumedActivity" in line)
               for line in dump.splitlines())


def run():
    observer = phone["api_observer"]()
    users = [u for u in observer("/Users") if u.get("Name") == "contract"]
    assert len(users) == 1 and not users[0]["Policy"]["IsAdministrator"]
    uid = users[0]["Id"]
    episodes = until(lambda: catalog(observer, uid), "exact two chapter-bearing synthetic episodes for contract user", seconds=120)
    item = episodes[0]
    item_id = item["Id"]
    assert not any(s.get("UserId") == uid and s.get("NowPlayingItem") for s in observer("/Sessions"))
    save("phone-chapter-catalog.json", [{"id": e["Id"], "episode": e["IndexNumber"],
         "runtime_ticks": e["RunTimeTicks"], "chapters": e["Chapters"]} for e in episodes])

    adb("shell", "pm", "clear", PACKAGE)
    phone["launch_jellyfin_household"]()
    tap_any(("Jellyfin modunu aç",))
    tap_any(("Continue", "Devam et"))
    route = tap_any(("Not now", "Şimdi değil", "Add server", "Sunucu ekle"))
    if route in ("Not now", "Şimdi değil"):
        tap_any(("Add server", "Sunucu ekle"))
    edit(0, "http://10.0.2.2:8096")
    hide_ime()
    tap_any(("Connect", "Bağlan"))
    tap_any(("Add user", "Kullanıcı ekle"))
    edit(0, "contract")
    hide_ime()
    tap_any(("Login", "Giriş yap"))
    tap_any(("Search movies and TV shows", "Film ve Dizileri ara", "Search", "Ara"), seconds=90)
    edit(0, "Episode 01")
    hide_ime()
    tap_any(("Episode 01",), seconds=90)
    tap_any(("Play", "Oynat", "Play the media", "Medyayı oynat"), seconds=90)
    until(player_foreground, "actual phone PlayerActivity", seconds=60)
    before = until(lambda: session(observer, uid, item_id, False), "episode one plays on server", seconds=90)
    until(lambda: (s := session(observer, uid, item_id, False)) and s["id"] == before["id"]
          and s["ticks"] >= before["ticks"] + 20_000_000, "same episode advances", seconds=60)
    adb("shell", "input", "keyevent", "127")
    paused = until(lambda: session(observer, uid, item_id, True), "same episode pauses", seconds=30)
    assert paused["id"] == before["id"] and paused["ticks"] < 600_000_000
    save("phone-chapter-before.json", paused)

    tap_any(("Chapters", "Bölümler"), seconds=30)
    def chapter_dialog():
        root = tree()
        if root is None:
            return None
        if not any(n.get("package") == PACKAGE and n.get("text") == "Chapters"
                   for n in root.iter("node")):
            return None
        if not any(n.get("package") == PACKAGE and n.get("text") == "Part Two"
                   for n in root.iter("node")):
            return None
        return root
    opened = until(chapter_dialog, "phone chapter dialog with Part Two row", seconds=30)
    snapshot("phone-chapter-dialog.xml", opened)
    tap_any(("Part Two",), seconds=30)
    until(lambda: not any(n.get("package") == PACKAGE and n.get("text") == "Part Two"
                         for n in (tree().iter("node") if tree() is not None else [])),
          "chapter dialog row dismissed", seconds=30)

    def landed():
        current = session(observer, uid, item_id, True)
        return current if current and current["id"] == paused["id"] and abs(current["ticks"] - TARGET) <= 20_000_000 else None
    seek = until(landed, "same paused phone session at 180 seconds", seconds=45)
    save("phone-chapter-seek.json", seek)
    adb("shell", "input", "keyevent", "126")
    resumed = until(lambda: session(observer, uid, item_id, False), "same episode resumes", seconds=45)
    assert resumed["id"] == paused["id"] and TARGET - 20_000_000 <= resumed["ticks"] <= TARGET + 150_000_000
    last = until(lambda: (s := session(observer, uid, item_id, False))
                 and s["id"] == paused["id"] and s["ticks"] >= resumed["ticks"] + 30_000_000,
                 "same phone session advances after chapter seek", seconds=90)
    assert player_foreground()
    save("phone-chapter-navigation.json", {"chapter": "Part Two", "target_ticks": TARGET,
        "before_ticks": paused["ticks"], "landed_ticks": seek["ticks"],
        "resumed_ticks": resumed["ticks"], "last_ticks": last["ticks"],
        "advance_ticks": last["ticks"] - resumed["ticks"], "same_item": True, "same_session": True,
        "scope": "Installed phone chapter row selection and same server session seek/resume; not all markers, dynamic duration, phone/TV visual parity or physical device acceptance."})
    print("PASS actual phone chapter selection and same episode progression", flush=True)


if __name__ == "__main__":
    assert len(sys.argv) == 1
    run()
