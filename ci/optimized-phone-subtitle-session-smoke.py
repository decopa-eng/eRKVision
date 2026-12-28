"""Synthetic installed phone test: document picker, track selection and player lifetime."""
import json
import os
from pathlib import Path
import runpy
import time
import xml.etree.ElementTree as ET

assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
h = runpy.run_path(str(Path(__file__).with_name("jellyfin-phone-smoke.py")), run_name="phone_server_helpers")
adb, tree, until, center, tap_any, edit = (h[k] for k in ("adb", "tree", "until", "center", "tap_any", "edit"))
P = h["PACKAGE"]
assert P == "com.decopa.erkvision"
phone = h["phone"]
LOAD = ("Load from device", "Cihazdan yükle")
SYNC = ("Subtitle sync", "Altyazı senkronizasyonu")
FIRST = "erkvision-session-first.srt"
DUP = "erkvision-session-duplicate.srt"
E = Path("evidence")

def nodes(root, predicate):
    return [] if root is None else [n for n in root.iter("node") if n.get("package")==P
        and center(n.get("bounds","")) is not None and predicate(n)]

def labels(root, values):
    return nodes(root,lambda n:n.get("text") in values or n.get("content-desc") in values)

def tracks(root, name):
    return nodes(root,lambda n:name in (n.get("text") or "") or name in (n.get("content-desc") or ""))

def action(root, values):
    parents={} if root is None else {c:p for p in root.iter() for c in p}
    positions=set()
    for n in labels(root,values):
        while n is not None and n.get("package")==P and n.get("enabled")!="false":
            if n.get("clickable")=="true" and n.get("enabled")=="true":
                pos=center(n.get("bounds",""))
                if pos: positions.add(pos)
                break
            n=parents.get(n)
    return next(iter(positions)) if len(positions)==1 else None

def press(pos):
    adb("shell","input","tap",str(pos[0]),str(pos[1]))

def owned_press(values):
    press(until(lambda:action(tree(),values),"owned control "+repr(values),30))

def foreground():
    dump=adb("shell","dumpsys","activity","activities").stdout
    return any(P+"/" in l and "PlayerActivity" in l and ("mResumedActivity" in l or
               "topResumedActivity" in l) for l in dump.splitlines())

def open_sheet():
    def buttons(root):
        return nodes(root,lambda n:n.get("resource-id","").endswith(":id/btn_subtitle")
                     and n.get("enabled")=="true" and n.get("clickable")=="true")
    assert foreground()
    root=until(tree,"player hierarchy")
    if labels(root,LOAD): return
    if not buttons(root):
        # PlayerActivity's keyboard handler explicitly shows controls for Tab.
        # A paused player keeps them visible through the accessibility dump.
        # Never toggle an unidentified video surface during active playback.
        adb("shell","input","keyevent","KEYCODE_TAB")
    def target():
        found=buttons(tree())
        return center(found[0].get("bounds")) if len(found)==1 else None
    press(until(target,"enabled owned subtitle control",30))
    until(lambda:labels(tree(),LOAD),"subtitle track sheet",30)

def pick(filename):
    owned_press(LOAD)
    until(phone["document_picker_visible"],"actual Android DocumentsUI",30)
    def file_pos():
        root=tree()
        if root is None:return None
        matches=[n for n in root.iter("node") if "documentsui" in (n.get("package") or "").lower()
                 and n.get("text")==filename and center(n.get("bounds",""))]
        return phone["find_target"](root,filename) if len(matches)==1 else None
    if not file_pos():
        if phone["document_downloads_root"](tree()) is None:phone["tap"]("Show roots",scroll=False)
        press(until(lambda:phone["document_downloads_root"](tree()),"DocumentsUI Downloads",30))
    press(until(file_pos,"exact synthetic subtitle document "+filename,30))
    until(lambda:not phone["document_picker_visible"]() and foreground(),"return to player",45)

def capture(name, predicate):
    def observed():
        root=tree()
        return root if labels(root,LOAD) and predicate(root) else None
    root=until(observed,"track evidence "+name,45)
    (E/(name+".xml")).write_bytes(ET.tostring(root,encoding="utf-8"))

def close_sheet():
    owned_press(("Close","Kapat"))
    until(lambda:not labels(tree(),LOAD) and foreground(),"closed subtitle sheet",30)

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
    for name in (FIRST,DUP):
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
    initial_delta=advance("initial")
    print("PASS initial server playback advances",initial_delta,flush=True)
    pause_for_sheet()
    absent=lambda root:not tracks(root,FIRST) and not tracks(root,DUP)
    present=lambda root:len(tracks(root,FIRST))==1 and not tracks(root,DUP)
    capture("initial-empty",absent)
    pick(FIRST)
    capture("first-import",lambda root:present(root) and action(root,SYNC))
    # Turn selection off first. Duplicate import must re-enable selection without a new label.
    owned_press(("None","Hiçbiri"))
    capture("selection-off",lambda root:present(root) and labels(root,SYNC) and not action(root,SYNC))
    pick(DUP)
    capture("duplicate-reselected",lambda root:present(root) and action(root,SYNC))
    print("PASS actual DocumentsUI import and same-content track reselection",flush=True)
    close_sheet()
    resume_after_sheet()
    first_delta=advance("after import")
    adb("shell","input","keyevent","4")
    until(lambda:not foreground() and bool(labels(tree(),(h["TITLE"],))),"normal return to same film",60)
    until(lambda:not active(),"actual server playback stopped",60)
    play()
    advance("new player")
    pause_for_sheet()
    capture("new-session-empty",absent)
    pick(FIRST)
    capture("new-session-reimport",lambda root:present(root) and action(root,SYNC))
    close_sheet()
    resume_after_sheet()
    last_delta=advance("new session after reimport")
    print("PASS normal player recreation excludes old track and accepts reimport",flush=True)
    result={"actual_document_picker":True,"same_content_track_reselected":True,
            "new_session_track_empty":True,"reimport":True,"first_advance_ticks":first_delta,
            "last_advance_ticks":last_delta,
            "scope":"installed track list, sync eligibility and advancing server playback; not rendered cues or cache bytes"}
    (E/"subtitle-session-runtime.json").write_text(json.dumps(result,indent=2)+"\n")

if __name__=="__main__":
    run()
