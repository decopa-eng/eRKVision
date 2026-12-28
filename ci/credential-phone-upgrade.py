"""Same-signer optimized upgrade using only a synthetic Jellyfin account."""
import argparse
import json
import os
from pathlib import Path
import runpy

assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
legacy = runpy.run_path(str(Path(__file__).with_name("optimized-phone-subtitle-session-smoke.py")), run_name="credential_upgrade_helpers")
h, adb, tree, until, tap_any, edit, foreground, press = (legacy[k] for k in ("h","adb","tree","until","tap_any","edit","foreground","press"))
P = h["PACKAGE"]
assert P == "com.decopa.erkvision"

def run(stage):
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip() == "35"
    obs = h["api_observer"]()
    users = [u for u in obs("/Users") if u["Name"] == h["USERNAME"]]
    assert len(users) == 1 and not users[0]["Policy"]["IsAdministrator"]
    uid = users[0]["Id"]
    items = [i for i in obs("/Items?recursive=true&includeItemTypes=Movie&searchTerm=Long%20Movie")["Items"] if i["Name"] == h["TITLE"]]
    assert len(items) == 1 and items[0]["RunTimeTicks"] > 2_400_000_000
    item = items[0]["Id"]
    E = Path("evidence")
    search = ("Search movies and TV shows","Film ve Dizileri ara","Search","Ara")
    def active():
        return [s for s in obs("/Sessions") if s.get("UserId")==uid and (s.get("NowPlayingItem") or {}).get("Id")==item]
    def playing():
        rows = [s for s in active() if not (s.get("PlayState") or {}).get("IsPaused",True)]
        if len(rows) != 1: return None
        s=rows[0]
        if not s.get("DeviceId"): return None
        return (s["Id"],s["DeviceId"],(s.get("PlayState") or {}).get("PositionTicks",0))
    if stage == "before":
        assert not (E/"before.json").exists()
        h["launch_jellyfin_household"]()
        tap_any(("Jellyfin modunu aç",))
        tap_any(("Continue","Devam et"))
        route=tap_any(("Not now","Şimdi değil","Add server","Sunucu ekle"))
        if route in ("Not now","Şimdi değil"): tap_any(("Add server","Sunucu ekle"))
        edit(0,"http://10.0.2.2:8096")
        h["hide_ime_if_visible"]()
        tap_any(("Connect","Bağlan"))
        tap_any(("Add user","Kullanıcı ekle"))
        edit(0,h["USERNAME"])
        h["hide_ime_if_visible"]()
        tap_any(("Login","Giriş yap"))
    else:
        old=json.loads((E/"before.json").read_text())
        assert old["user_id"]==uid and old["item_id"]==item
        # No credentials, server address or login actions are permitted after update.
        result=adb("shell","am","start","-W","-n",h["phone"]["ACTIVITY"],timeout=45)
        assert result.returncode==0
        def route():
            root=tree()
            if root is None: return None
            for label in (*search,"Jellyfin modunu aç"):
                if h["find_target"](root,label): return label
            return None
        label=until(route,"retained Jellyfin route or household entry",90)
        if label=="Jellyfin modunu aç": tap_any((label,))
    tap_any(search,90)
    edit(0,"Long Movie")
    tap_any((h["TITLE"],),90)
    tap_any(("Play","Oynat","Play the media","Medyayı oynat"),90)
    until(foreground,"actual server PlayerActivity",60)
    ack=h["immersive_education_ack"](tree())
    if ack is not None:
        press(ack)
        until(lambda:h["immersive_education_ack"](tree()) is None,"immersive acknowledgement",15)
    first=until(playing,"authenticated playback",90)
    if stage=="after": assert first[1]==old["device_id"]
    def advanced():
        current=playing()
        return current if current and current[:2]==first[:2] and current[2]>=first[2]+30_000_000 else None
    last=until(advanced,"server-observed advancing playback",90)
    assert foreground()
    report={"user_id":uid,"item_id":item,"device_id":last[1],"advance_ticks":last[2]-first[2],"login_actions":stage=="before"}
    if stage=="after": report["same_device_user_item"]=True
    (E/(stage+".json")).write_text(json.dumps(report,indent=2)+"\n")
    print("PASS "+("baseline authenticated playback" if stage=="before" else "updated app retained account and authenticated playback without login"),flush=True)
    adb("shell","am","force-stop",P)

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("stage",choices=("before","after"))
    run(p.parse_args().stage)
