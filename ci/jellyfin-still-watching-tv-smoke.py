"""TV F-067 runtime using the phone-qualified synthetic fixture and D-pad only."""
import json
import os
from pathlib import Path
import runpy
import sys
import time
import urllib.parse
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
common = runpy.run_path(str(HERE / "jellyfin-still-watching-phone-smoke.py"), run_name="shared_fixture")
guard = runpy.run_path(str(HERE / "tv-still-watching-guard.py"), run_name="tv_prompt_guard")
PACKAGE, TITLE, CASES, TICKS = (common[k] for k in ("PACKAGE", "TITLE", "CASES", "TICKS"))
# A strict substring prevents the existing generic focus helper from accepting
# the equally named editable field as the series result.
SEARCH_QUERY = "Countdown Fixture"
episode_pair, active_session, seed_preferences, selected_preferences, prompt_absent = (
    common[k] for k in ("episode_pair", "active_session", "seed_preferences", "selected_preferences", "prompt_absent"))
prompt_state, dpad_ok_allowed = (guard[k] for k in ("prompt_state", "dpad_ok_allowed"))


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


series_focus_allowed = owned_action_focused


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


def self_test():
    root = ET.Element("hierarchy")
    node = ET.SubElement(root, "node", package=PACKAGE, focused="true", enabled="true",
                         clickable="true", attrib={"class": "android.view.View"})
    ET.SubElement(node, "node", package=PACKAGE, text=TITLE)
    assert series_focus_allowed(root, TITLE)
    node.set("class", "android.widget.EditText")
    assert not series_focus_allowed(root, TITLE)
    node.set("class", "android.view.View")
    node[0].set("package", "other.app")
    assert not series_focus_allowed(root, TITLE)
    node[0].set("package", PACKAGE)
    ET.SubElement(root, "node", focused="true", package=PACKAGE)
    assert not series_focus_allowed(root, TITLE)
    assert not series_focus_allowed(None, TITLE)
    for title in (TITLE, TITLE + " (2020)"):
        assert SEARCH_QUERY in title and SEARCH_QUERY != title
        field = ET.Element("node", package=PACKAGE, text=SEARCH_QUERY, focused="true",
                           enabled="true", clickable="true", attrib={"class": "android.widget.EditText"})
        assert not series_focus_allowed(field, title)
    hub = ET.fromstring(f'<hierarchy><node package="{PACKAGE}" text="Aile profilleri"/></hierarchy>')
    server = ET.fromstring(f'<hierarchy><node package="{PACKAGE}" text="Jellyfin modunu aç" focused="true" enabled="true" clickable="true" class="android.widget.Button"/></hierarchy>')
    events = []
    views = iter((hub, server))
    select_household_server(lambda: next(views), lambda label: events.append(label), lambda code: events.append(code), report=False)
    assert events == ["Jellyfin modunu aç", 23]
    events.clear()
    views = iter((hub, hub))
    try:
        select_household_server(lambda: next(views), lambda label: events.append(label), lambda code: events.append(code), report=False)
    except AssertionError as error:
        assert str(error) == "server action not uniquely focused"
    else:
        raise AssertionError("unfocused server action accepted")
    assert events == ["Jellyfin modunu aç"]
    print("PASS TV series focus guard", flush=True)
    print("PASS TV household offscreen route guard", flush=True)


def run():
    assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    tv = runpy.run_path(str(Path(__file__).with_name("jellyfin-tv-smoke.py")), run_name="tv_episode_helpers")
    adb, tree, until, key, select, enter = (tv[k] for k in ("adb", "tree", "until", "key", "select", "enter"))
    assert tv["PACKAGE"] == PACKAGE
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.build.version.sdk").stdout.strip() == "36"
    assert "android.software.leanback" in adb("shell", "pm", "list", "features").stdout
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
        return any(PACKAGE + "/dev.jdtech.jellyfin.MainActivity" in line and
                   ("mResumedActivity" in line or "topResumedActivity" in line)
                   for line in dump.splitlines())

    def login_and_play(name, series_name):
        assert "Success" in adb("shell", "pm", "clear", PACKAGE).stdout
        Path("evidence", name + "-seed-preferences.xml").write_text(seed_preferences(adb))
        tv["tv"]["launch_tv"]()
        select_household_server(lambda: until(tree, "owned household hierarchy"), tv["focus"], key)
        select(("Continue", "Devam et"))
        route = select(("Not now", "Şimdi değil", "Add server", "Sunucu ekle"))
        if route in ("Not now", "Şimdi değil"):
            select(("Add server", "Sunucu ekle"))
        enter(("Server address", "Sunucu adresi"), "http://10.0.2.2:8096")
        select(("Connect", "Bağlan"))
        select(("Add user", "Kullanıcı ekle"))
        enter(("Username", "Kullanıcı adı"), name)
        select(("Login", "Giriş yap"))

        def home_or_drawer():
            root = tree()
            if root is None:
                return None
            labels = {n.get("text") for n in root.iter("node") if n.get("package") == PACKAGE
                      and n.get("class") != "android.widget.EditText"}
            if labels.intersection(("Search", "Ara")) and labels.intersection(("Home", "Ana sayfa", "Ana Sayfa")):
                return "drawer"
            if series_name in labels and labels.intersection(("Suggestions", "Öneriler", "Latest Shows", "Latest TV Shows", "Latest TV shows")):
                return "home"
            return None
        route = until(home_or_drawer, "owned TV home or drawer for synthetic series", 90)
        if route == "home":
            key(4)
            until(lambda: home_or_drawer() == "drawer", "TV drawer opened", 30)
        select(("Search", "Ara"))
        assert SEARCH_QUERY in series_name and SEARCH_QUERY != series_name
        enter(("Search movies, shows, episodes…", "Filmleri, dizileri, bölümleri arayın…"), SEARCH_QUERY)
        tv["focus"](series_name)
        root = until(tree, "TV focused series result", 30)
        assert series_focus_allowed(root, series_name), "focused series result is ambiguous or editable"
        key(23)
        print("UI action: exact series poster", flush=True)
        pref_path = "shared_prefs/" + PACKAGE + "_preferences.xml"
        raw = adb("exec-out", "run-as", PACKAGE, "cat", pref_path).stdout
        actual, expected = selected_preferences(raw)
        Path("evidence", name + "-preplay-preferences.json").write_text(json.dumps(actual, indent=2))
        assert actual == expected, "seeded playback preferences changed after login"
        select(("Play", "Oynat"))
        until(player_foreground, "actual TV MainActivity", 60)
        until(tv["playing_media_session"], "actual owned TV media session playing", 45)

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
            state = prompt_state(root)
            remaining = state[0] if state else None
            target = state is not None and (not confirm or state[1] == "continue")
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
            assert dpad_ok_allowed(fresh, "continue"), "prompt expired or continue lost focus before actual input"
            Path("evidence", name + "-before-dpad.xml").write_bytes(ET.tostring(fresh))
            key(23)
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
        # TV is a single activity. Back can close controls before leaving playback.
        for _ in range(2):
            if active_session(get("/Sessions"), uid) is None:
                break
            key(4)
            time.sleep(2)
        until(lambda: active_session(get("/Sessions"), uid) is None, "TV normal exit clears session", 60)
        results.append({"confirm": confirm, "first_last_position_ticks": last_first,
                        "first_duration_ticks": first["RunTimeTicks"],
                        "second_observed_position_ticks": next_session[2] if next_session else None,
                        "observed_prompt_remaining_seconds": prompt_remaining,
                        "timeout_closed_after_sample_seconds": timeout_closed_after})
    Path("evidence/still-watching.json").write_text(json.dumps({
        "cases": results,
        "limits": "actual TV debug UI and D-pad, synthetic typed preferences seeded before first launch; no settings UI, physical, or late callback injection",
    }, indent=2) + "\n")


if __name__ == "__main__":
    self_test()
    if "--self-test" not in sys.argv:
        run()
