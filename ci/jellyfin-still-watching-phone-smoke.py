"""Actual phone still-watching confirmation and timeout, isolated synthetic Jellyfin."""
import base64
import json
import xml.etree.ElementTree as ET
import os
from pathlib import Path
import runpy
import re
import sys
import time
import urllib.parse

PACKAGE = "com.decopa.erkvision.debug"
TITLE = "eRKVISION Countdown Fixture"
CASES = (("contract-on", True), ("contract-off", False))  # True: confirm; False: timeout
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



def prompt_target(root, center):
    """Only a unique app-owned native dialog and its actual continue button."""
    if root is None:
        return None
    own = [n for n in root.iter("node") if n.get("package") == PACKAGE]
    titles = [n for n in own if n.get("text") == "Are you still watching?"]
    yes = [n for n in own if (n.get("text") or "").casefold() == "yes, keep playing"
           and n.get("class") == "android.widget.Button"
           and n.get("enabled") == "true" and n.get("clickable") == "true"]
    no = [n for n in own if (n.get("text") or "").casefold() == "stop"
          and n.get("class") == "android.widget.Button"
          and n.get("enabled") == "true" and n.get("clickable") == "true"]
    if len(titles) != 1 or len(yes) != 1 or len(no) != 1:
        return None
    return center(yes[0].get("bounds", ""))


def prompt_seconds(root):
    if root is None:
        return None
    seconds = []
    for node in root.iter("node"):
        if node.get("package") != PACKAGE:
            continue
        match = re.fullmatch(r"Pausing in (\d+)s if there's no response\.", node.get("text", ""))
        if match:
            seconds.append(int(match.group(1)))
    return seconds[0] if len(seconds) == 1 and 1 <= seconds[0] <= 30 else None


def prompt_absent(root):
    if root is None:
        return False
    own = [n for n in root.iter("node") if n.get("package") == PACKAGE]
    return bool(own) and not any(n.get("text") == "Are you still watching?" for n in own)


def seed_preferences(adb):
    # Only after guarded pm clear on the disposable debug package, before
    # launching any activity. These are actual typed app preferences, not
    # injected playback events, and no existing account data is overwritten.
    root = ET.Element("map")
    ET.SubElement(root, "boolean", name="pref_player_still_watching_enabled", value="true")
    for key, value in (("after_episodes", 1), ("after_minutes", 0), ("prompt_timeout_seconds", 30)):
        ET.SubElement(root, "int", name="pref_player_still_watching_" + key, value=str(value))
    raw = ET.tostring(root, encoding="utf-8", xml_declaration=True)
    encoded = base64.b64encode(raw).decode("ascii")
    path = "shared_prefs/" + PACKAGE + "_preferences.xml"
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "run-as " + PACKAGE + " sh -c 'mkdir -p shared_prefs && printf %s " +
        encoded + " | base64 -d > " + path + "'")
    observed = adb("exec-out", "run-as", PACKAGE, "cat", path).stdout
    assert ET.tostring(ET.fromstring(observed)) == ET.tostring(root)
    return observed


def selected_preferences(raw):
    """Report only the four synthetic playback preferences, never account tokens."""
    expected = {
        "pref_player_still_watching_enabled": ("boolean", "true"),
        "pref_player_still_watching_after_episodes": ("int", "1"),
        "pref_player_still_watching_after_minutes": ("int", "0"),
        "pref_player_still_watching_prompt_timeout_seconds": ("int", "30"),
    }
    actual = {}
    for node in ET.fromstring(raw):
        key = node.get("name")
        if key in expected:
            assert key not in actual, "duplicate still-watching preference"
            actual[key] = (node.tag, node.get("value"))
    return actual, expected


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
    dialog = f'''<hierarchy>
      <node package="{PACKAGE}" text="Are you still watching?"/>
      <node package="{PACKAGE}" text="Yes, keep playing" class="android.widget.Button" enabled="true" clickable="true" bounds="[20,40][140,100]"/>
      <node package="{PACKAGE}" text="Stop" class="android.widget.Button" enabled="true" clickable="true"/>
    </hierarchy>'''
    assert prompt_target(ET.fromstring(dialog), center) == "[20,40][140,100]"
    for invalid in (dialog.replace(PACKAGE, "foreign.app"),
                    dialog.replace('enabled="true"', 'enabled="false"'),
                    dialog.replace("Are you still watching?", "Unrelated"),
                    dialog.replace("Stop", "Cancel"),
                    dialog.replace("</hierarchy>", f'<node package="{PACKAGE}" text="Are you still watching?"/></hierarchy>')):
        assert prompt_target(ET.fromstring(invalid), center) is None
    assert prompt_target(ET.fromstring(dialog.replace("Yes, keep playing", "YES, KEEP PLAYING").replace("Stop", "STOP")), center) == "[20,40][140,100]"
    assert prompt_target(ET.fromstring(dialog.replace("Yes, keep playing", "Yes, keep playing now")), center) is None
    print("PASS eight exact owned prompt selector cases")
    countdown = f'<hierarchy><node package="{PACKAGE}" text="Pausing in 24s if there\'s no response."/></hierarchy>'
    assert prompt_seconds(ET.fromstring(countdown)) == 24
    for invalid in (countdown.replace("24s", "0s"), countdown.replace("24s", "31s"),
                    countdown.replace(PACKAGE, "foreign.app"),
                    countdown.replace("</hierarchy>", countdown.split("<hierarchy>")[1].split("</hierarchy>")[0] + "</hierarchy>")):
        assert prompt_seconds(ET.fromstring(invalid)) is None
    assert not prompt_absent(None)
    assert not prompt_absent(ET.fromstring(dialog))
    assert not prompt_absent(ET.fromstring(countdown.replace(PACKAGE, "foreign.app")))
    assert prompt_absent(ET.fromstring(countdown))
    print("PASS nine countdown and owned closure guard cases")
    raw = '<map><boolean name="pref_player_still_watching_enabled" value="true"/><string name="secret">not exported</string></map>'
    actual, expected = selected_preferences(raw)
    assert actual == {"pref_player_still_watching_enabled": ("boolean", "true")}
    assert actual != expected
    assert "secret" not in actual
    try:
        selected_preferences(raw.replace("</map>", '<int name="pref_player_still_watching_enabled" value="1"/></map>'))
    except AssertionError:
        pass
    else:
        raise AssertionError("duplicate preference admitted")
    print("PASS scoped preference diagnostic guards")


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
        Path("evidence", name + "-seed-preferences.xml").write_text(seed_preferences(adb))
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
        pref_path = "shared_prefs/" + PACKAGE + "_preferences.xml"
        raw = adb("exec-out", "run-as", PACKAGE, "cat", pref_path).stdout
        actual, expected = selected_preferences(raw)
        Path("evidence", name + "-preplay-preferences.json").write_text(json.dumps(actual, indent=2))
        assert actual == expected, "seeded playback preferences changed after login"
        tap(("Play", "Oynat", "Play the media", "Medyayı oynat"), seconds=90)
        until(player_foreground, "actual episode PlayerActivity", 60)
        # Handle only the already-reviewed external Android immersive education.
        ack = helpers["immersive_education_ack"](tree())
        if ack is not None:
            adb("shell", "input", "tap", str(ack[0]), str(ack[1]))
            until(lambda: helpers["immersive_education_ack"](tree()) is None,
                  "system immersive education closed", 15)

    results = []
    for name, confirm in CASES:
        uid = users[name]["Id"]
        user = get("/Users/" + uid)
        config = user["Configuration"]
        config["EnableNextEpisodeAutoPlay"] = True
        jf.call("POST", "/Users/" + uid + "/Configuration", config)
        assert get("/Users/" + uid)["Configuration"]["EnableNextEpisodeAutoPlay"] is True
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
        last_first = started[2]
        prompt_root = None
        prompt_sample_started = None
        prompt_remaining = None
        observation_started = time.monotonic()
        deadline = observation_started + 120
        samples = Path("evidence", name + "-prompt-samples.jsonl")
        while time.monotonic() < deadline:
            current = active_session(get("/Sessions"), uid)
            if current is not None and current[0] == started[0] and current[1] == first["Id"]:
                last_first = max(last_first, current[2])
            # Observe UI independently of server progress; a stale report must
            # not hide the dialog. Retain the separate near-end acceptance gate.
            sample_started = time.monotonic()
            root = tree()
            remaining = prompt_seconds(root)
            target = prompt_target(root, helpers["center"])
            owned_title = root is not None and any(
                n.get("package") == PACKAGE and n.get("text") == "Are you still watching?"
                for n in root.iter("node"))
            if root is not None:
                Path("evidence", name + "-last-ui.xml").write_bytes(ET.tostring(root))
                if owned_title:
                    Path("evidence", name + "-owned-title.xml").write_bytes(ET.tostring(root))
            with samples.open("a", encoding="utf-8") as out:
                out.write(json.dumps({
                    "elapsed_s": round(sample_started - observation_started, 3),
                    "session": current, "expected_session": started[0],
                    "first_id": first["Id"], "first_duration_ticks": first["RunTimeTicks"],
                    "max_first_ticks": last_first, "owned_title": owned_title,
                    "ui_available": root is not None,
                    "target_available": bool(target), "remaining_s": remaining,
                }) + "\n")
            assert current is None or (current[0] == started[0] and current[1] == first["Id"]), "advanced before user decision"
            if target and remaining is not None:
                prompt_root = root
                prompt_sample_started = sample_started
                prompt_remaining = remaining
                break
            time.sleep(1)
        assert prompt_root is not None and player_foreground(), "no real owned still-watching dialog"
        Path("evidence", name + "-prompt.xml").write_bytes(ET.tostring(prompt_root))
        assert last_first >= first["RunTimeTicks"] - 15*TICKS, "prompt observed without sufficient near-end server progress"
        # Both cases must have stopped/paused the original server session
        # before any user confirmation; do not accept a second episode.
        def first_stopped():
            current = active_session(get("/Sessions"), uid)
            if current is None:
                return True
            assert current[0] == started[0] and current[1] == first["Id"]
            return current[3]
        until(first_stopped, "first episode stopped or paused at prompt", 8)
        print("PASS owned still-watching dialog before next episode; confirm=" + str(confirm).lower(), flush=True)
        next_session = None
        timeout_closed_after = None
        if confirm:
            fresh = tree()
            target = prompt_target(fresh, helpers["center"])
            assert target is not None, "prompt expired before actual input"
            adb("shell", "input", "tap", str(target[0]), str(target[1]))
            def playing_second():
                current = active_session(get("/Sessions"), uid)
                if current is None:
                    return None
                assert current[0] == started[0] and current[1] in (first["Id"], second["Id"])
                if current[1] == second["Id"] and not current[3] and current[2] >= 3*TICKS:
                    return current
                return None
            next_session = until(playing_second, "confirmed exact second episode advances", 60)
            assert player_foreground()
            print("PASS timely actual confirmation advances second episode", flush=True)
        else:
            # The actual prompt must disappear without input and the next
            # episode must remain unstarted throughout and after expiration.
            ended = False
            observation_end = time.monotonic() + 45
            while time.monotonic() < observation_end:
                assert first_stopped()
                root = tree()
                if prompt_absent(root) and not ended:
                    # UI snapshot is asynchronous and seconds are rounded up.
                    # A clearly premature disappearance must not count as timeout.
                    timeout_closed_after = time.monotonic() - prompt_sample_started
                    assert timeout_closed_after >= prompt_remaining - 2, "prompt disappeared before observed deadline"
                    ended = True
                assert player_foreground()
                time.sleep(1)
            assert ended and first_stopped(), "no observed timeout closure"
            final = tree()
            assert prompt_absent(final)
            Path("evidence", name + "-timeout.xml").write_bytes(ET.tostring(final))
            data = get("/Items/" + second["Id"] + "?userId=" + uid).get("UserData") or {}
            assert not data.get("Played") and not data.get("PlaybackPositionTicks", 0)
            print("PASS unanswered prompt expires without second episode for 45 seconds", flush=True)
        adb("shell", "input", "keyevent", "4")
        until(lambda: not player_foreground() and active_session(get("/Sessions"), uid) is None,
              "normal exit clears session", 60)
        results.append({"confirm": confirm, "first_last_position_ticks": last_first,
                        "first_duration_ticks": first["RunTimeTicks"],
                        "second_observed_position_ticks": next_session[2] if next_session else None,
                        "observed_prompt_remaining_seconds": prompt_remaining,
                        "timeout_closed_after_sample_seconds": timeout_closed_after})
    Path("evidence/still-watching.json").write_text(json.dumps({
        "cases": results,
        "limits": "actual phone debug UI, synthetic typed preferences seeded before first launch; no settings UI, TV, physical, or late callback injection",
    }, indent=2) + "\n")


if __name__ == "__main__":
    self_test()
    if "--self-test" not in sys.argv:
        run()
