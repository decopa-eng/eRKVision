"""Bounded, authenticated startup readiness for the disposable loopback fixture only."""
import json
import os
from pathlib import Path
import runpy
import subprocess
import time
import urllib.error

def wait_for_restart(peer, item, server, expected, seconds=90):
    deadline = time.monotonic() + seconds
    last = None
    while time.monotonic() < deadline:
        try:
            info = peer.request("GET", "/System/Info/Public")
        except urllib.error.HTTPError as error:
            if error.code not in (502, 503, 504):
                raise
            last = "public HTTP " + str(error.code)
        except (OSError, json.JSONDecodeError) as error:
            last = "public " + type(error).__name__
        else:
            # A partial startup payload is not a server identity. A supplied
            # conflicting identity must always fail, even during startup.
            if isinstance(info, dict):
                identity = info.get("Id")
                if identity is not None and identity != "":
                    assert identity == server, "restarted fixture identity changed"
                product = info.get("ProductName")
                if product is not None and product != "":
                    assert product == "Jellyfin Server", "unexpected server product"
                if identity == server and product == "Jellyfin Server" and info.get("StartupWizardCompleted") is True:
                    try:
                        checkpoint = peer.state(item)
                    except urllib.error.HTTPError as error:
                        if error.code not in (502, 503, 504):
                            raise
                        last = "authenticated HTTP " + str(error.code)
                    except (OSError, json.JSONDecodeError) as error:
                        last = "authenticated " + type(error).__name__
                    else:
                        assert checkpoint == expected, "restarted fixture checkpoint changed"
                        return {"same_server": True, "authenticated_checkpoint_ticks": checkpoint[0],
                                "favorite": checkpoint[1], "played": checkpoint[2]}
                else:
                    last = "incomplete public startup fields"
            else:
                last = "incomplete public startup payload"
        time.sleep(1)
    raise AssertionError("Fixture API readiness timeout: " + str(last))

def preflight():
    assert os.environ.get("CI") == "true"
    name = os.environ["EPHYRA_TEST_SERVER_NAME"]
    assert name == "erkvision-contract-jellyfin"
    client = runpy.run_path(str(Path(__file__).with_name("jellyfin-cross-device-smoke.py")))["Client"]
    peer = client("contract", "erkvision-restart-readiness-ci")
    info = peer.request("GET", "/System/Info/Public")
    server = info["Id"]
    assert server and info["ProductName"] == "Jellyfin Server" and info["StartupWizardCompleted"] is True
    item = peer.catalog()["Id"]
    initial = peer.state(item)
    assert initial == (0, False, False)
    subprocess.run(["docker", "stop", "-t", "5", name], check=True, timeout=25)
    subprocess.run(["docker", "start", name], check=True, timeout=30)
    result = wait_for_restart(peer, item, server, initial)
    Path("evidence/restart-preflight.json").write_text(json.dumps(result, indent=2) + "\n")
    print("PASS actual fixture restart readiness before TV assembly", flush=True)

if __name__ == "__main__":
    preflight()
