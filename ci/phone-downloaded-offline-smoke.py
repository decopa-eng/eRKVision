"""Installed phone: download authorized synthetic media, restart, isolate Android networking, play.

No private storage access, injected database rows, owner credentials, or root.
Run only on the disposable CI emulator with the pinned loopback Jellyfin fixture.
"""
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import time
import xml.etree.ElementTree as ET

assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
legacy = runpy.run_path(str(Path(__file__).with_name("optimized-phone-subtitle-session-smoke.py")),
                        run_name="offline_helpers")
h, adb, tree, until, edit, foreground, press, action = (legacy[k] for k in
    ("h", "adb", "tree", "until", "edit", "foreground", "press", "action"))
P = h["PACKAGE"]
assert P == "com.decopa.erkvision"
E = Path("evidence")
SEARCH = ("Search movies and TV shows", "Film ve Dizileri ara", "Search", "Ara")
DOWNLOADS = ("Downloads", "İndirilenler")
PLAY = ("Play", "Oynat")
TITLE = h["TITLE"]


def owned(values, seconds=60):
    press(until(lambda: action(tree(), values), "owned action " + repr(values), seconds))


def labels(root, values):
    return legacy["labels"](root, values)


def snapshot(name, root):
    (E / (name + ".xml")).write_bytes(ET.tostring(root, encoding="utf-8"))


# Pinned English API35 fixture: the actual offline home exposes a navigation
# Downloads label and a second Downloads action in the unreachable card.
# Keep ambiguity rejection for every ordinary owned action.
def offline_downloads_route(root):
    if root is None:
        return None
    warning = labels(root, ("Can't reach the Jellyfin server",))
    explanation = labels(root, ("Your downloads still play.",))
    if not warning or not explanation:
        position = action(root, DOWNLOADS)
        return ("downloads", position) if position is not None else None
    # Prefer the unique card-local action when the actual accessibility subtree
    # exposes it. Never choose one of two global matches by index or coordinates.
    positions = set()
    for node in root.iter("node"):
        if node.get("package") != P:
            continue
        if (labels(node, ("Can't reach the Jellyfin server",)) and
            labels(node, ("Your downloads still play.",)) and labels(node, ("Retry",)) and
            not labels(node, ("Home", "Favorites", "My media"))):
            position = action(node, DOWNLOADS)
            if position is not None:
                positions.add(position)
    if len(positions) == 1:
        return ("downloads", next(iter(positions)))
    if positions:
        return None
    # Compose may flatten the card's subtree. Its unique Close control is
    # explicitly implemented to dismiss the card without changing navigation.
    # Require the observed offline card, exact retry and download labels, and
    # no foreign dialog before using the unique owned close action.
    if (len(warning) == 1 and len(explanation) == 1 and
        len(labels(root, ("Downloads",))) >= 2 and len(labels(root, ("Retry",))) == 1 and
        not any("permissioncontroller" in (n.get("package") or "").lower()
                or "documentsui" in (n.get("package") or "").lower()
                for n in root.iter("node"))):
        position = action(root, ("Close",))
        if position is not None:
            return ("dismiss", position)
    position = action(root, DOWNLOADS)
    return ("downloads", position) if position is not None else None


def configure_notification_fixture():
    # The download acceptance does not test notification-permission UX. Set only
    # this declared permission on the fresh disposable CI install, not owner devices.
    assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.build.version.sdk").stdout.strip() == "35"
    assert adb("shell", "am", "get-current-user").stdout.strip() == "0"
    assert P == "com.decopa.erkvision"
    installed = adb("shell", "pm", "path", "--user", "0", P).stdout.splitlines()
    assert len(installed) == 1 and installed[0].startswith("package:")
    permission = "android.permission.POST_NOTIFICATIONS"
    adb("shell", "pm", "grant", "--user", "0", P, permission)
    raw = adb("shell", "dumpsys", "package", P, timeout=30).stdout
    grants = re.findall(r"(?m)^\s*android\.permission\.POST_NOTIFICATIONS:\s*granted=(true|false)\b", raw)
    assert grants == ["true"], grants
    (E / "notification-fixture.json").write_text(json.dumps(
        {"package": P, "android_user": 0, "permission": permission, "granted": True,
         "scope": "fresh disposable API35 CI emulator only; notification prompt UX not tested"},
        indent=2) + "\n")


def media_state(raw):
    # Android 15 renders symbolic states such as PLAYING(3); older versions
    # render the number alone. Only a unique owned active session is eligible.
    names = ("NONE", "STOPPED", "PAUSED", "PLAYING", "FAST_FORWARDING",
             "REWINDING", "BUFFERING", "ERROR", "CONNECTING",
             "SKIPPING_TO_PREVIOUS", "SKIPPING_TO_NEXT", "SKIPPING_TO_QUEUE_ITEM")
    boundaries = list(re.finditer(r"(?m)^[ \t]*package=([^\s]+)[ \t]*$", raw))
    active = []
    for i, match in enumerate(boundaries):
        if match.group(1) != P:
            continue
        block = raw[match.end():boundaries[i+1].start() if i+1 < len(boundaries) else len(raw)]
        flags = re.findall(r"(?m)^[ \t]*active=(true|false)[ \t]*$", block)
        if flags == ["true"]:
            active.append(block)
        elif flags != ["false"]:
            return None
    if len(active) != 1:
        return None
    found = re.findall(
        r"(?m)^[ \t]*state=PlaybackState[ \t]*\{state=(?:(?P<label>[A-Z_]+)\((?P<named>\d+)\)|(?P<numeric>\d+)),[ \t]*position=(?P<position>-?\d+),",
        active[0],
    )
    if len(found) != 1:
        return None
    label, named, numeric, position = found[0]
    state, pos = int(named or numeric), int(position)
    if not 0 <= state < len(names) or pos < 0:
        return None
    if label and label != names[state]:
        return None
    return state, pos


def isolation(name):
    plane = adb("shell", "settings", "get", "global", "airplane_mode_on").stdout.strip()
    wifi = adb("shell", "settings", "get", "global", "wifi_on").stdout.strip()
    connectivity = adb("shell", "dumpsys", "connectivity", timeout=30).stdout
    (E / (name + "-connectivity.txt")).write_text(connectivity)
    # Fail closed rather than treating an unavailable/unknown network dump as offline.
    default = re.findall(r"(?im)^[ \t]*Active default network:[ \t]*(\S+)[ \t]*$", connectivity)
    if plane != "1" or wifi != "0" or [s.lower() for s in default] != ["none"]:
        return False
    server = subprocess.run(["docker", "inspect", "-f", "{{.State.Running}}",
        os.environ["EPHYRA_TEST_SERVER_NAME"]], text=True, capture_output=True, timeout=15, check=True)
    return server.stdout.strip() == "false"


def capture_download_connectivity(name):
    # Only disposable CI emulator network state; no application data or
    # credentials. Capture facts, do not change network policy or bypass it.
    raw = adb("shell", "dumpsys", "connectivity", timeout=30).stdout
    (E / (name + "-connectivity.txt")).write_text(raw)
    values = {}
    for key in ("airplane_mode_on", "wifi_on", "mobile_data"):
        values[key] = adb("shell", "settings", "get", "global", key, timeout=10).stdout.strip()
    (E / (name + "-network-settings.json")).write_text(json.dumps(values, indent=2) + "\n")


def run():
    assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell", "getprop", "ro.build.version.sdk").stdout.strip() == "35"
    assert adb("shell", "getprop", "ro.product.cpu.abi").stdout.strip() == "x86_64"
    assert os.environ["EPHYRA_TEST_SERVER_NAME"] == "erkvision-contract-jellyfin"
    obs = h["api_observer"]()
    users = [u for u in obs("/Users") if u["Name"] == h["USERNAME"]]
    assert len(users) == 1 and not users[0]["Policy"]["IsAdministrator"]
    assert users[0]["Policy"]["EnableContentDownloading"] is True
    items = [i for i in obs("/Items?recursive=true&includeItemTypes=Movie&searchTerm=Long%20Movie")["Items"]
             if i["Name"] == TITLE]
    assert len(items) == 1 and items[0]["RunTimeTicks"] > 2_400_000_000
    configure_notification_fixture()
    h["launch_jellyfin_household"]()
    owned(("Jellyfin modunu aç",))
    owned(("Continue", "Devam et"))
    # Existing helper navigates the known fixture's server setup and account.
    route = h["tap_any"](("Not now", "Şimdi değil", "Add server", "Sunucu ekle"))
    if route in ("Not now", "Şimdi değil"):
        owned(("Add server", "Sunucu ekle"))
    edit(0, "http://10.0.2.2:8096")
    h["hide_ime_if_visible"]()
    owned(("Connect", "Bağlan"))
    owned(("Add user", "Kullanıcı ekle"))
    edit(0, h["USERNAME"])
    h["hide_ime_if_visible"]()
    owned(("Login", "Giriş yap"))
    owned(SEARCH, 90)
    edit(0, "Long Movie")
    owned((TITLE,), 90)
    # Record the actual online transport before a transfer is requested. A
    # successful login over host loopback does not prove Android's active
    # network satisfies the download policy (internet, metered, roaming).
    capture_download_connectivity("before-download")
    owned(("Download", "İndir"), 90)
    owned(("Original quality", "Orijinal kalite"), 60)

    waiting_since = None
    def completed():
        nonlocal waiting_since
        root = tree()
        if root is None:
            return None
        # Do not guess a permission control. The sole notification grant was
        # verified before launch; an unexpected modal is diagnostic failure.
        if any(n.get("package") == "com.google.android.permissioncontroller"
               for n in root.iter("node")):
            snapshot("unexpected-permission-prompt", root)
            raise AssertionError("Unexpected permission dialog after fixture setup")
        if labels(root, (TITLE,)) and action(root, ("Delete download", "İndirileni sil")):
            return root
        if labels(root, ("Waiting for network", "Ağ bekleniyor")):
            if waiting_since is None:
                waiting_since = time.monotonic()
                snapshot("download-network-wait-first", root)
                capture_download_connectivity("download-network-wait-first")
            elif time.monotonic() - waiting_since >= 60:
                snapshot("download-network-wait-persistent", root)
                capture_download_connectivity("download-network-wait-persistent")
                raise AssertionError("Persistent download network-policy wait; inspect Android connectivity evidence")
        else:
            waiting_since = None
        return None

    snapshot("download-complete", until(completed, "actual movie download completed", 420))
    print("PASS synthetic original download completed through UI", flush=True)
    adb("shell", "am", "force-stop", P)
    assert not adb("shell", "pidof", P, check=False).stdout.strip()
    subprocess.run(["docker", "stop", "-t", "10", os.environ["EPHYRA_TEST_SERVER_NAME"]],
                   timeout=40, check=True, capture_output=True)
    adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
    adb("shell", "svc", "wifi", "disable")
    adb("shell", "svc", "data", "disable")
    until(lambda: isolation("before"), "airplane, Wi-Fi off, no default network, stopped Jellyfin", 60)
    h["launch_jellyfin_household"]()
    owned(("Jellyfin modunu aç",), 90)
    def route():
        root = tree()
        selected = offline_downloads_route(root)
        if selected is not None:
            return root, selected
        return None

    root, (kind, position) = until(route, "unambiguous offline Downloads route", 90)
    snapshot("offline-home", root)
    if kind == "dismiss":
        press(position)
        def dismissed():
            root = tree()
            if root is None or labels(root, ("Can't reach the Jellyfin server", "Your downloads still play.")):
                return None
            position = action(root, DOWNLOADS)
            return (root, position) if position is not None else None
        root, position = until(dismissed, "offline card dismissed and unique Downloads action", 30)
        snapshot("offline-home-dismissed", root)
    press(position)

    def downloaded():
        root = tree()
        # Only one downloaded item exists in the fresh disposable application.
        return root if labels(root, (TITLE,)) and action(root, PLAY) else None

    root = until(downloaded, "retained downloaded title and play control", 90)
    snapshot("offline-library", root)
    press(action(root, PLAY))
    until(foreground, "actual offline PlayerActivity", 60)
    ack = h["immersive_education_ack"](tree())
    if ack is not None:
        press(ack)
        until(lambda: h["immersive_education_ack"](tree()) is None, "immersive acknowledgement", 15)
    pid = adb("shell", "pidof", P).stdout.strip()
    assert pid.isdigit()

    def observe(state, name):
        def sample():
            if not foreground():
                return None
            raw = adb("shell", "dumpsys", "media_session", timeout=30).stdout
            # Retain the unfiltered first and last observation even when the
            # parser or playback-state assertion never matches.
            first_dump = E / (name + "-first-observed-media-session.txt")
            if not first_dump.exists():
                first_dump.write_text(raw)
            (E / (name + "-last-observed-media-session.txt")).write_text(raw)
            got = media_state(raw)
            if got is None or got[0] != state:
                return None
            (E / (name + "-media-session.txt")).write_text(raw)
            return got
        return until(sample, "owned local media session state " + str(state), 45)

    observe(3, "initial-playing")
    adb("shell", "input", "keyevent", "KEYCODE_MEDIA_PAUSE")
    first = observe(2, "first-paused")[1]
    adb("shell", "input", "keyevent", "KEYCODE_MEDIA_PLAY")
    observe(3, "resumed")
    time.sleep(5)
    adb("shell", "input", "keyevent", "KEYCODE_MEDIA_PAUSE")
    last = observe(2, "last-paused")[1]
    assert last - first >= 2000, (first, last)
    assert adb("shell", "pidof", P).stdout.strip() == pid
    assert isolation("after")
    adb("shell", "input", "keyevent", "4")
    until(lambda: not foreground(), "normal return from offline player", 60)
    result = {"download_completed_ui": True, "cold_process_relaunch": True, "server_stopped": True,
              "airplane_mode": True, "wifi_disabled": True, "no_default_network": True,
              "downloaded_title_observed": True, "paused_position_before_ms": first,
              "paused_position_after_ms": last, "advance_ms": last-first, "same_process": True,
              "scope": "synthetic original download and local player media-session progress, not physical output or byte-for-byte media verification"}
    (E / "offline-playback.json").write_text(json.dumps(result, indent=2) + "\n")
    print("PASS downloaded playback progresses after process restart with Android network isolated and Jellyfin stopped", flush=True)


def capture_failed_player_controls():
    # Diagnostic only, after recording the original failed state. Tab shows the
    # existing PlayerActivity controls without seeking or toggling playback.
    if not foreground():
        return
    for index in range(2):
        if not foreground():
            break
        adb("shell", "input", "keyevent", "KEYCODE_TAB", timeout=10)
        root = tree()
        if root is not None:
            snapshot("failure-player-controls-" + str(index), root)
            time_nodes = {}
            for name in ("exo_position", "exo_duration"):
                matches = [n.get("text") for n in root.iter("node")
                           if n.get("package") == P and n.get("resource-id") == P + ":id/" + name
                           and n.get("text")]
                if len(matches) == 1:
                    time_nodes[name] = matches[0]
            (E / ("failure-player-times-" + str(index) + ".json")).write_text(
                json.dumps(time_nodes, indent=2) + "\n")
        if index == 0:
            time.sleep(3)


if __name__ == "__main__":
    try:
        run()
    except Exception:
        # Retain the exact hierarchy (including resource IDs, bounds and ownership)
        # for diagnostic failures, rather than relying on textual labels alone.
        try:
            failed = tree()
            if failed is not None:
                snapshot("failure-screen", failed)
        except Exception:
            pass
        # Capture diagnostics independently; one failed diagnostic must not
        # suppress the original failure or prevent other evidence.
        for name, args in (
            ("failure-media-session.txt", ("shell", "dumpsys", "media_session")),
            ("failure-activities.txt", ("shell", "dumpsys", "activity", "activities")),
        ):
            try:
                (E / name).write_text(adb(*args, timeout=30, check=False).stdout)
            except Exception:
                pass
        try:
            failed_pid = adb("shell", "pidof", P, check=False, timeout=10).stdout.strip()
            if failed_pid.isdigit():
                # Only decoder/player warnings in a bounded synthetic process log;
                # never upload general app logs or HTTP/authentication traces.
                raw = adb("logcat", "-d", "--pid=" + failed_pid, "-t", "400", "-v", "brief",
                          "ExoPlayerImplInternal:W", "MediaCodec:W", "MediaCodecVideoRenderer:W",
                          "MediaCodecAudioRenderer:W", "AudioTrack:W", "*:S",
                          timeout=30, check=False).stdout
                raw = re.sub(r"(?i)(?:https?|file)://[^\\s]+", "[redacted-uri]", raw)
                raw = re.sub(r"(?i)(?:authorization|x-emby-token|api[_-]?key|access[_-]?token|token)\\s*[:=].*",
                             "[redacted-credential]", raw)
                (E / "failure-player-decoder-log.txt").write_text(raw)
        except Exception:
            pass
        try:
            capture_failed_player_controls()
        except Exception:
            pass
        raise
