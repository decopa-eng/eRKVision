"""Focused installed phone verification: cancel the actual subtitle picker, then reopen and import."""
import json
from pathlib import Path
import runpy

# Reuse the qualified synthetic-server setup, owned controls and DocumentsUI selectors.
legacy = runpy.run_path(str(Path(__file__).with_name("optimized-phone-subtitle-session-smoke.py")),
                        run_name="subtitle_session_helpers")
h, adb, tree, until, center, tap_any, edit, phone, LOAD, SYNC, FIRST, DUP, E = (
    legacy[k] for k in ("h","adb","tree","until","center","tap_any","edit","phone",
                        "LOAD","SYNC","FIRST","DUP","E"))
foreground, press, owned_press, open_sheet, pick, capture, tracks, labels, action, close_sheet = (
    legacy[k] for k in ("foreground","press","owned_press","open_sheet","pick","capture",
                        "tracks","labels","action","close_sheet"))

def run():
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip()=="x86_64"
    obs=h["api_observer"]()
    users=[u for u in obs("/Users") if u["Name"]==h["USERNAME"]]
    assert len(users)==1 and not users[0]["Policy"]["IsAdministrator"]
    uid=users[0]["Id"]
    items=[i for i in obs("/Items?recursive=true&includeItemTypes=Movie&searchTerm=Long%20Movie")["Items"]
           if i["Name"]==h["TITLE"]]
    assert len(items)==1 and items[0]["RunTimeTicks"]>2_400_000_000
    item=items[0]["Id"]
    body="1\n00:00:01,000 --> 00:00:10,000\nİstanbul ışık şğüöç\n"
    adb("shell","mkdir","-p","/sdcard/Download")
    for name in (FIRST,):
        path=Path(name)
        path.write_bytes(body.encode("utf-8"))
        remote="/sdcard/Download/"+name
        adb("push",str(path),remote,timeout=30)
        adb("shell","am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+remote,check=False)
    h["launch_jellyfin_household"]()
    tap_any(("Jellyfin modunu aç",))
    tap_any(("Continue","Devam et"))
    route=tap_any(("Not now","Şimdi değil","Add server","Sunucu ekle"))
    if route in ("Not now","Şimdi değil"):tap_any(("Add server","Sunucu ekle"))
    edit(0,"http://10.0.2.2:8096")
    h["hide_ime_if_visible"]()
    tap_any(("Connect","Bağlan"))
    tap_any(("Add user","Kullanıcı ekle"))
    edit(0,h["USERNAME"])
    h["hide_ime_if_visible"]()
    tap_any(("Login","Giriş yap"))
    tap_any(("Search movies and TV shows","Film ve Dizileri ara","Search","Ara"),90)
    edit(0,"Long Movie")
    tap_any((h["TITLE"],),90)
    def play():
        tap_any(("Play","Oynat","Play the media","Medyayı oynat"),90)
        until(foreground,"actual server PlayerActivity",60)
        ack=h["immersive_education_ack"](tree())
        if ack is not None:
            press(ack)
            until(lambda:h["immersive_education_ack"](tree()) is None,"immersive acknowledgement",15)
    def active():
        return [s for s in obs("/Sessions") if s.get("UserId")==uid and
                (s.get("NowPlayingItem") or {}).get("Id")==item]
    def playing():
        rows=[s for s in active() if not (s.get("PlayState") or {}).get("IsPaused",True)]
        if len(rows)!=1:return None
        return rows[0]["Id"],(rows[0].get("PlayState") or {}).get("PositionTicks",0)
    def advance(label):
        first=until(playing,label+" playing",90)
        def advanced():
            current=playing()
            return current if current and current[0]==first[0] and current[1]>=first[1]+30_000_000 else None
        last=until(advanced,label+" advances",90)
        return last[1]-first[1]
    def pause_for_sheet():
        assert foreground()
        adb("shell","input","keyevent","KEYCODE_MEDIA_PAUSE")
        def paused():
            rows=active()
            return len(rows)==1 and (rows[0].get("PlayState") or {}).get("IsPaused") is True
        until(paused,"same synthetic item explicitly paused",30)
        open_sheet()
        print("PASS paused player subtitle controls opened",flush=True)
    def resume_after_sheet():
        assert foreground()
        adb("shell","input","keyevent","KEYCODE_MEDIA_PLAY")
        until(playing,"same synthetic item explicitly resumed",45)
    play()
    advance("initial")
    pause_for_sheet()
    absent=lambda root:not tracks(root,FIRST) and not tracks(root,DUP)
    present=lambda root:len(tracks(root,FIRST))==1 and not tracks(root,DUP)
    capture("initial-empty",absent)
    before = active()
    assert len(before) == 1 and before[0]["PlayState"]["IsPaused"] is True
    owned_press(LOAD)
    until(phone["document_picker_visible"], "actual Android DocumentsUI for cancel", 30)
    adb("shell","input","keyevent","KEYCODE_BACK")
    until(lambda: not phone["document_picker_visible"]() and foreground(),
          "cancel returns to actual player",45)
    open_sheet()
    capture("cancel-empty",absent)
    after = active()
    assert len(after) == 1 and after[0]["Id"] == before[0]["Id"]
    assert after[0]["PlayState"]["IsPaused"] is True
    print("PASS actual subtitle picker cancel retains paused item without a track",flush=True)

    pick(FIRST)
    capture("reopened-import",lambda root:present(root) and action(root,SYNC))
    close_sheet()
    resume_after_sheet()
    delta = advance("after cancel and reimport")
    print("PASS actual subtitle picker reopens and imports after cancellation",flush=True)
    result={"actual_document_picker":True,"cancelled_without_track":True,
            "same_paused_server_session":True,"reopened_import":True,
            "advance_ticks":delta,
            "scope":"installed picker cancel/reopen, owned track list and server progress; not cue rendering, ABA race, or physical PiP"}
    (E/"subtitle-picker-cancel-runtime.json").write_text(json.dumps(result,indent=2)+"\n")

if __name__=="__main__":
    run()
