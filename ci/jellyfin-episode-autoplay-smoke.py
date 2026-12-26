"""Actual phone UI -> isolated Jellyfin -> two episodes, no synthetic playback reports."""
import json
import os
from pathlib import Path
import runpy
import sys
import time
import urllib.parse

PACKAGE = "com.decopa.erkvision.debug"
TITLE = "eRKVISION Countdown Fixture"
CASES = (("contract-on", True), ("contract-off", False))
TICKS = 10_000_000


def episode_pair(items):
    selected = [x for x in items if x.get("ParentIndexNumber") == 1]
    assert len(selected) == 2, "expected exactly two first-season fixture episodes"
    pair = sorted(selected, key=lambda x: x["IndexNumber"])
    assert [x["IndexNumber"] for x in pair] == [1, 2]
    assert len({x["Id"] for x in pair}) == 2
    assert all(44 * TICKS <= x["RunTimeTicks"] <= 46 * TICKS for x in pair)
    return pair


def active_session(sessions, uid):
    relevant = [s for s in sessions if s.get("UserId") == uid and s.get("NowPlayingItem")]
    assert len(relevant) <= 1, "ambiguous synthetic user playback sessions"
    if not relevant:
        return None
    s = relevant[0]
    state = s.get("PlayState") or {}
    return (s["Id"], s["NowPlayingItem"]["Id"], state.get("PositionTicks", 0),
            state.get("IsPaused", True))


def series_poster_target(root, series_name, center):
    """Select one app-owned poster action, never the identically named search field."""
    if root is None:
        return None
    parents = {child: parent for parent in root.iter() for child in parent}
    posters = [n for n in root.iter("node") if n.get("package") == PACKAGE
               and n.get("content-desc") == series_name + " poster"]
    if len(posters) != 1:
        return None
    node = posters[0]
    while node is not None and node.get("package") == PACKAGE:
        if node.get("enabled") != "true" or node.get("class") == "android.widget.EditText":
            return None
        if node.get("clickable") == "true":
            return center(node.get("bounds", ""))
        node = parents.get(node)
    return None


def self_test():
    sample = [{"Id": str(i), "ParentIndexNumber": 1, "IndexNumber": i,
               "RunTimeTicks": 45 * TICKS} for i in (2, 1)]
    assert [x["Id"] for x in episode_pair(sample)] == ["1", "2"]
    for bad in (sample[:1], sample + sample[:1], [dict(sample[0], RunTimeTicks=1), sample[1]]):
        try:
            episode_pair(bad)
        except AssertionError:
            pass
        else:
            raise AssertionError("invalid fixture admitted")
    s = {"Id": "session", "UserId": "synthetic", "NowPlayingItem": {"Id": "one"},
         "PlayState": {"PositionTicks": TICKS, "IsPaused": False}}
    assert active_session([s], "other") is None
    assert active_session([s], "synthetic") == ("session", "one", TICKS, False)
    try:
        active_session([s, dict(s, Id="duplicate")], "synthetic")
    except AssertionError:
        pass
    else:
        raise AssertionError("ambiguous sessions admitted")
    print("PASS episode fixture and session admission self-test")
    # Reproduce the observed collision between an editable query and a result card.
    import xml.etree.ElementTree as ET
    xml = f'''<hierarchy>
      <node package="{PACKAGE}" class="android.widget.EditText" text="{TITLE}"
            clickable="true" enabled="true" bounds="[156,48][1044,132]"/>
      <node package="{PACKAGE}" clickable="true" enabled="true" bounds="[156,182][428,660]">
        <node package="{PACKAGE}" content-desc="{TITLE} poster" enabled="true"
              clickable="false" bounds="[156,182][428,594]"/>
        <node package="{PACKAGE}" text="{TITLE}" enabled="true"/>
      </node>
    </hierarchy>'''
    center = lambda bounds: bounds
    assert series_poster_target(ET.fromstring(xml), TITLE, center) == "[156,182][428,660]"
    for bad in (xml.replace(TITLE + " poster", "other poster"),
                xml.replace('content-desc="' + TITLE + ' poster" enabled="true"',
                            'content-desc="' + TITLE + ' poster" enabled="false"'),
                xml.replace(PACKAGE, "foreign.app"),
                xml.replace("</hierarchy>", f'<node package="{PACKAGE}" content-desc="{TITLE} poster" enabled="true" clickable="true" bounds="[1,1][2,2]"/></hierarchy>')):
        assert series_poster_target(ET.fromstring(bad), TITLE, center) is None
    print("PASS exact series poster selector self-test")


def run():
    assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    helpers = runpy.run_path(str(Path(__file__).with_name("jellyfin-phone-smoke.py")), run_name="episode_helpers")
    adb, tree, until = (helpers[k] for k in ("adb", "tree", "until"))
    assert helpers["PACKAGE"] == PACKAGE
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.build.version.sdk").stdout.strip() == "35"
    assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
    fixture = Path("fixture").resolve()
    assert fixture.is_relative_to(Path.cwd().resolve())
    sys.path.insert(0, str(fixture))
    import jf
    assert jf.URL == "http://localhost:8096"
    jf.login_admin()
    get = lambda path: jf.call("GET", path)
    info = get("/System/Info/Public")
    assert info["StartupWizardCompleted"] is True and info["ServerName"] == "Ephyra Test"
    users = {u["Name"]: u for u in get("/Users")}
    assert all(name in users and not users[name]["Policy"]["IsAdministrator"] for name, _ in CASES)

    def player_foreground():
        dump = adb("shell", "dumpsys", "activity", "activities").stdout
        return any("PlayerActivity" in line and PACKAGE in line and
                   ("mResumedActivity" in line or "topResumedActivity" in line)
                   for line in dump.splitlines())

    def own_series_visible(series_name):
        root = tree()
        return root is not None and any(n.get("package") == PACKAGE and
            n.get("text") == series_name and n.get("class") != "android.widget.EditText"
            for n in root.iter("node")) and not any(
                n.get("package") == PACKAGE and n.get("class") == "android.widget.EditText"
                and n.get("text") == TITLE for n in root.iter("node"))

    def login_and_play(name, series_name):
        # Fresh disposable app data only, after emulator identity and isolated server checks.
        assert "Success" in adb("shell", "pm", "clear", PACKAGE).stdout
        helpers["launch_jellyfin_household"]()
        tap = helpers["tap_any"]
        edit = helpers["edit"]
        hide = helpers["hide_ime_if_visible"]
        tap(("Jellyfin modunu aç",))
        tap(("Continue", "Devam et"))
        route = tap(("Not now", "Şimdi değil", "Add server", "Sunucu ekle"))
        if route in ("Not now", "Şimdi değil"):
            tap(("Add server", "Sunucu ekle"))
        edit(0, "http://10.0.2.2:8096")
        hide()
        tap(("Connect", "Bağlan"))
        tap(("Add user", "Kullanıcı ekle"))
        edit(0, name)
        hide()
        tap(("Login", "Giriş yap"))
        tap(("Search movies and TV shows", "Film ve Dizileri ara", "Search", "Ara"), seconds=90)
        edit(0, TITLE)
        hide()
        x, y = until(lambda: series_poster_target(tree(), series_name, helpers["center"]),
                     "unique app-owned series poster", 90)
        adb("shell", "input", "tap", str(x), str(y))
        print("UI action: exact series poster", flush=True)
        tap(("Play", "Oynat", "Play the media", "Medyayı oynat"), seconds=90)
        until(player_foreground, "actual episode PlayerActivity", 60)
        # Handle only the already-reviewed external Android immersive education.
        ack = helpers["immersive_education_ack"](tree())
        if ack is not None:
            adb("shell", "input", "tap", str(ack[0]), str(ack[1]))
            until(lambda: helpers["immersive_education_ack"](tree()) is None,
                  "system immersive education closed", 15)

    results = []
    for name, autoplay in CASES:
        uid = users[name]["Id"]
        user = get("/Users/" + uid)
        config = user["Configuration"]
        config["EnableNextEpisodeAutoPlay"] = autoplay
        jf.call("POST", "/Users/" + uid + "/Configuration", config)
        assert get("/Users/" + uid)["Configuration"]["EnableNextEpisodeAutoPlay"] is autoplay
        query = urllib.parse.urlencode(dict(userId=uid, recursive="true", includeItemTypes="Series", searchTerm=TITLE))
        series = [i for i in get("/Items?" + query)["Items"] if i["Name"] in (TITLE, TITLE + " (2020)")]
        assert len(series) == 1
        query = urllib.parse.urlencode(dict(userId=uid, recursive="true", includeItemTypes="Episode",
                                            parentId=series[0]["Id"]))
        first, second = episode_pair(get("/Items?" + query)["Items"])
        for item in (first, second):
            data = get("/Items/" + item["Id"] + "?userId=" + uid).get("UserData") or {}
            assert not data.get("Played") and not data.get("PlaybackPositionTicks", 0)
        assert active_session(get("/Sessions"), uid) is None
        login_and_play(name, series[0]["Name"])
        def playing_first():
            s = active_session(get("/Sessions"), uid)
            if s is not None:
                assert s[1] == first["Id"], "wrong initial episode"
                if not s[3] and s[2] > 0:
                    return s
            return None
        started = until(playing_first, "first episode playing on real server", 90)
        print("PASS first synthetic episode playing; autoplay=" + str(autoplay).lower(), flush=True)
        last_first = started[2]
        next_session = None
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            s = active_session(get("/Sessions"), uid)
            if s is not None:
                assert s[0] == started[0], "unexpected second client"
                if s[1] == first["Id"]:
                    last_first = max(last_first, s[2])
                elif s[1] == second["Id"]:
                    assert autoplay, "autoplay off started second episode"
                    if not s[3] and s[2] >= 3 * TICKS:
                        next_session = s
                        break
                else:
                    raise AssertionError("unexpected episode in playback")
            elif not autoplay and not player_foreground():
                break
            time.sleep(1)
        assert last_first >= first["RunTimeTicks"] - 15 * TICKS, "no observed near-end playback"
        if autoplay:
            assert next_session is not None and player_foreground(), "no automatic second episode"
            print("PASS server autoplay on advances real phone to second episode", flush=True)
            adb("shell", "input", "keyevent", "4")
            until(lambda: not player_foreground() and active_session(get("/Sessions"), uid) is None,
                  "normal exit stops second episode", 60)
        else:
            assert next_session is None and not player_foreground()
            until(lambda: own_series_visible(series[0]["Name"]) and active_session(get("/Sessions"), uid) is None,
                  "autoplay off returns to actual series", 60)
            # Keep observing; a late automatic advance may not be hidden by a momentary stop.
            end = time.monotonic() + 20
            while time.monotonic() < end:
                assert active_session(get("/Sessions"), uid) is None and not player_foreground()
                time.sleep(1)
            print("PASS server autoplay off stops without second episode for 20 seconds", flush=True)
        results.append({"autoplay": autoplay, "first_last_position_ticks": last_first,
                        "first_duration_ticks": first["RunTimeTicks"],
                        "second_observed_position_ticks": next_session[2] if next_session else None})
    Path("evidence/episode-autoplay.json").write_text(json.dumps({
        "cases": results,
        "limits": "actual app UI and isolated Jellyfin server default preference, no controlled delayed response, no TV or physical output",
    }, indent=2) + "\n")


if __name__ == "__main__":
    self_test()
    if "--self-test" not in sys.argv:
        run()
