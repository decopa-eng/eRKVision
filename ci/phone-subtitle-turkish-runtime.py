"""Installed phone: explicit Windows-1254 import and exact decoded sync cue."""
import json
from pathlib import Path
import runpy
import hashlib
import re
import xml.etree.ElementTree as ET

# Reuse the qualified synthetic-server setup, owned controls and DocumentsUI selectors.
legacy = runpy.run_path(str(Path(__file__).with_name("optimized-phone-subtitle-session-smoke.py")),
                        run_name="subtitle_session_helpers")
h, adb, tree, until, center, tap_any, edit, phone, LOAD, SYNC, FIRST, DUP, E = (
    legacy[k] for k in ("h","adb","tree","until","center","tap_any","edit","phone",
                        "LOAD","SYNC","FIRST","DUP","E"))
foreground, press, owned_press, open_sheet, pick, capture, tracks, labels, action, close_sheet = (
    legacy[k] for k in ("foreground","press","owned_press","open_sheet","pick","capture",
                        "tracks","labels","action","close_sheet"))

TURKISH = ("Load Turkish (Windows-1254)", "Türkçe yükle (Windows-1254)")
CAPTURE = ("Capture spoken line", "Konuşulan satırı yakala")
CUE = "İstanbul ışık ŞĞÜÖÇ şğüöç"
FILE = "erkvision-turkish-legacy.srt"
CORRECTED = FILE + " [Windows-1254]"

def pick_turkish():
    owned_press(TURKISH)
    until(phone["document_picker_visible"], "actual Android DocumentsUI", 30)
    def file_pos():
        root = tree()
        if root is None:
            return None
        matches = [n for n in root.iter("node") if "documentsui" in (n.get("package") or "").lower()
                   and n.get("text") == FILE and center(n.get("bounds", ""))]
        return phone["find_target"](root, FILE) if len(matches) == 1 else None
    if not file_pos():
        if phone["document_downloads_root"](tree()) is None:
            phone["tap"]("Show roots", scroll=False)
        press(until(lambda: phone["document_downloads_root"](tree()), "DocumentsUI Downloads", 30))
    press(until(file_pos, "exact Windows-1254 synthetic document", 30))
    until(lambda: not phone["document_picker_visible"]() and foreground(), "return to player", 45)

def reveal_owned(values, clickable=True):
    # Scroll only inside the app-owned scrollable sheet, never an unidentified video area.
    for attempt in range(4):
        root = until(tree, "owned sheet hierarchy", 15)
        found = action(root, values) if clickable else labels(root, values)
        if found:
            return found
        scrolls = [n for n in root.iter("node") if n.get("package") == h["PACKAGE"]
                   and n.get("scrollable") == "true" and center(n.get("bounds", ""))]
        assert len(scrolls) == 1, "No unique owned scrollable sheet"
        x1,y1,x2,y2 = map(int,re.findall(r"\d+", scrolls[0].get("bounds")))
        assert y2-y1 > 100
        x = (x1+x2)//2
        adb("shell","input","swipe",str(x),str(y1+int((y2-y1)*0.8)),str(x),str(y1+int((y2-y1)*0.2)),"400")
    return until(lambda: action(tree(),values) if clickable else labels(tree(),values), "owned sheet "+repr(values), 30)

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
    body="1\n00:00:01,000 --> 00:03:00,000\n"+CUE+"\n"
    adb("shell","mkdir","-p","/sdcard/Download")
    for name in (FILE,):
        path=Path(name)
        raw=body.encode("windows-1254")
        assert raw.decode("windows-1252") != body
        path.write_bytes(raw)
        (E/"fixture.srt").write_bytes(raw)
        (E/"fixture.sha256").write_text(hashlib.sha256(raw).hexdigest()+"\n")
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
    before=active()
    assert len(before)==1 and before[0]["PlayState"]["IsPaused"] is True
    reveal_owned(TURKISH)
    capture("turkish-controls",lambda root:action(root,TURKISH) and not tracks(root,FILE))
    pick_turkish()
    capture("turkish-import",lambda root:len(labels(root,(CORRECTED,)))==1 and
            not labels(root,(FILE,)) and action(root,SYNC))
    current=active()
    assert len(current)==1 and current[0]["Id"]==before[0]["Id"] and current[0]["PlayState"]["IsPaused"] is True
    owned_press(SYNC)
    press(reveal_owned(CAPTURE))
    reveal_owned((CUE,),clickable=False)
    root=until(lambda: (r if len(labels(r:=tree(),(CUE,)))==1 else None),
               "exact decoded Turkish cue in owned sync sheet",30)
    assert not labels(root,(CUE.encode("windows-1254").decode("windows-1252"),))
    (E/"turkish-cue.xml").write_bytes(ET.tostring(root,encoding="utf-8"))
    print("PASS explicit Windows-1254 import exposes exact Turkish cue in sync sheet",flush=True)
    owned_press(("Close","Kapat"))
    until(foreground,"foreground after sync sheet closed",30)
    resume_after_sheet()
    delta=advance("after Turkish import")
    assert playing()[0]==before[0]["Id"]
    print("PASS same synthetic playback resumes after Turkish import",flush=True)
    result={"actual_document_picker":True,"explicit_legacy_action":True,
            "corrected_track":CORRECTED,"exact_sync_cue":CUE,
            "same_paused_session":True,"advance_ticks":delta,
            "scope":"installed actual picker and sync cue text; not on-video pixel rendering, usable TV picker or physical acceptance"}
    (E/"turkish-subtitle-runtime.json").write_text(json.dumps(result,ensure_ascii=False,indent=2)+"\n")

if __name__=="__main__":
    run()
