"""Exact candidate APK: translate a known SRT, preserve source, add and select actual track."""
from pathlib import Path
import json
import os
import runpy
import sys
import re
import unittest
import xml.etree.ElementTree as ET

h=runpy.run_path(str(Path(__file__).with_name("phone-profile-smoke.py")))
adb,tap,until,visible,tree=(h[k] for k in ("adb","tap","until","visible","tree"))
zip_ui=runpy.run_path(str(Path(__file__).with_name("integrated-zip-phone-smoke.py")))
PACKAGE=h["PACKAGE"]

def track(root,kind):
    """Accept one visible app-owned native track row with the exact label field."""
    if root is None:
        return None
    matches=[]
    for node in root.iter("node"):
        label=node.get("text","")
        plain=label.removeprefix("Seçili: ")
        if (node.get("package")==PACKAGE and h["center"](node.get("bounds",""))
                and re.match(r"^[1-9]\d* · ",plain)
                and kind in plain.split(" · ")[1:]):
            matches.append(label)
    assert len(matches)<=1,("Ambiguous native track",kind,matches)
    return matches[0] if matches else None

def selected_track(root,kind):
    label=track(root,kind)
    return label if label and label.startswith("Seçili: ") else None
def own_label(*labels):
    root=tree()
    return next((label for label in labels if h["own_visible_text"](root,label)),None)

def tap_own(*labels):
    def locate():
        r=tree()
        if r is None:return None
        for label in labels:
            if h["own_visible_text"](r,label):
                pos=zip_ui["owned_target"](r,label,{PACKAGE})
                if pos:return pos
        return None
    pos=until(locate,"app-owned enabled control: "+ " / ".join(labels),seconds=40)
    adb("shell","input","tap",str(pos[0]),str(pos[1]))

def run(root,reference_path):
    root=Path(root)
    reference=json.loads(Path(reference_path).read_text())
    rows=reference["cases"]
    assert len(rows)==8
    def timestamp(ms):
        return f"{ms//3600000:02}:{ms//60000%60:02}:{ms//1000%60:02},{ms%1000:03}"
    def srt(field):
        return "\n\n".join(f"{i+1}\n{timestamp(1000+i*4000)} --> {timestamp(3500+i*4000)}\n{row[field]}" for i,row in enumerate(rows))+"\n\n"
    source=srt("source")
    expected=srt("translation")
    (root/"erkvision-translation-source.srt").write_text(source,encoding="utf-8")
    assert os.environ.get("CI")=="true" and os.environ.get("ANDROID_SERIAL")=="emulator-5554"
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    h["fresh_two_profiles"]()
    remote="/sdcard/Download/"
    adb("shell","mkdir","-p",remote)
    for name in ("erkvision-translation-video.mp4","erkvision-translation-source.srt"):
        adb("push",str(root/name),remote+name,timeout=60)
        zip_ui["exact_fixture_digest"](root/name,remote+name)
        adb("shell","am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+remote+name,check=False)
    def pick(name):
        zip_ui["select_downloads_document"](name)
    tap("Video ve altyazı dosyası aç")
    pick("erkvision-translation-video.mp4")
    pick("erkvision-translation-source.srt")
    until(lambda:visible("İlk görüntü alındı · Video boyutu: 640 × 360"),"actual player first frame",seconds=45)
    tap_own("İngilizce SRT’yi Türkçeye çevir (deneysel)","Translate English SRT to Turkish (experimental)")
    tap_own("Seçili İngilizce SRT’yi çevir","Translate selected English SRT")
    until(lambda:own_label("Türkçe parçayı ekle","Add Turkish track"),"complete local translation",seconds=180)
    # Verify exact isolated synthetic session output via the debuggable APK, not a real user.
    package=PACKAGE
    def app_files():
        r=adb("shell","run-as",package,"find","cache/erkvision-local-subtitles","-type","f").stdout.splitlines()
        return [x.strip() for x in r if x.strip().endswith(".srt")]
    files=app_files()
    assert len(files)==2,files
    translated=[x for x in files if x.endswith("/erkvision-translated-tr.srt")]
    assert len(translated)==1
    original=[x for x in files if x not in translated]
    assert len(original)==1
    assert adb("shell","run-as",package,"cat",original[0]).stdout.strip()==source.strip()
    assert adb("shell","run-as",package,"cat",translated[0]).stdout.strip()==expected.strip()
    print("PASS actual local translated SRT equals independent reference; original unchanged",flush=True)
    tap_own("Türkçe parçayı ekle","Add Turkish track")
    until(lambda:own_label("Türkçe parça eklendi. Ses ve altyazı menüsünden Türkçe veya orijinali seçin.","Turkish track added. Select it or the original in the track menu."),"actual track added",seconds=60)
    tap("Tamam",scroll=False)
    tap("Ses ve altyazı seçimi",scroll=False)
    tr=h["dialog_find"](lambda root:track(root,"Türkçe (yerel AI)"))
    if not tr.startswith("Seçili: "):
        tap_own(tr)
        until(lambda:selected_track(tree(),"Türkçe (yerel AI)"),"actual translated native text track selected")
    print("PASS Turkish track selected in actual native player",flush=True)
    original_track=h["dialog_find"](lambda root:track(root,"Harici altyazı"))
    if not original_track.startswith("Seçili: "):
        tap_own(original_track)
        until(lambda:selected_track(tree(),"Harici altyazı"),"original subtitle selected again")
    print("PASS original native subtitle remains selectable",flush=True)
    tap("Tamam",scroll=False)
    tap("Kapat ve konumu kaydet",scroll=False)
    until(lambda:visible("Aile profilleri"),"normal player exit")
    until(zip_ui["side_root_empty"],"translation session private workspace cleaned",seconds=45)
    zip_ui["exact_fixture_digest"](root/"erkvision-translation-source.srt",remote+"erkvision-translation-source.srt")
    print("PASS translation session cleanup preserves external original SRT",flush=True)

class Checks(unittest.TestCase):
    def test_track_requires_visible_owned_exact_field(self):
        root=ET.Element("hierarchy")
        attrs={"package":PACKAGE,"text":"Seçili: 1 · tr · Türkçe (yerel AI) · application/x-subrip","bounds":"[10,10][100,50]"}
        node=ET.SubElement(root,"node",attrs)
        self.assertEqual(selected_track(root,"Türkçe (yerel AI)"),attrs["text"])
        self.assertIsNone(track(root,"Türkçe"))
        node.set("package","other.app")
        self.assertIsNone(track(root,"Türkçe (yerel AI)"))
        node.set("package",PACKAGE)
        node.set("bounds","[0,0][0,0]")
        self.assertIsNone(track(root,"Türkçe (yerel AI)"))

    def test_unselected_and_duplicate_track_rows(self):
        root=ET.Element("hierarchy")
        attrs={"package":PACKAGE,"text":"2 · Harici altyazı · application/x-subrip","bounds":"[10,10][100,50]"}
        ET.SubElement(root,"node",attrs)
        self.assertEqual(track(root,"Harici altyazı"),attrs["text"])
        self.assertIsNone(selected_track(root,"Harici altyazı"))
        ET.SubElement(root,"node",{**attrs,"bounds":"[10,60][100,100]"})
        with self.assertRaises(AssertionError):
            track(root,"Harici altyazı")

if __name__=="__main__":
    if sys.argv[1:]==["--self-test"]:
        unittest.main(argv=[sys.argv[0]],verbosity=2)
    elif len(sys.argv)==3:
        run(sys.argv[1],sys.argv[2])
    else:
        raise SystemExit("Expected fixture directory and reference JSON, or --self-test")
