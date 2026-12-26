"""Disposable phone UI fixture: actual two-language Media3 track selection, not AVR output."""
import os
import re
import runpy
import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

h=runpy.run_path(str(Path(__file__).with_name("translation-player-runtime.py")))
phone=h["h"]
adb,tree,until,tap_own=(h[n] for n in ("adb","tree","until","tap_own"))
PACKAGE=h["PACKAGE"]

def audio_row(root,language):
    if root is None:
        return None
    matches=[]
    accepted={"en":{"en","eng"},"tr":{"tr","tur"}}[language]
    for n in root.iter("node"):
        label=n.get("text","")
        fields=label.removeprefix("Seçili: ").split(" · ")
        if (n.get("package")==PACKAGE and phone["center"](n.get("bounds",""))
                and len(fields)>=3 and re.fullmatch(r"[1-9]\d*",fields[0])
                and fields[1].lower() in accepted
                and any(field.startswith("audio/") for field in fields[2:])):
            matches.append(label)
    assert len(matches)<=1,("ambiguous audio row",language,matches)
    return matches[0] if matches else None

def selected(root,language):
    row=audio_row(root,language)
    return row if row and row.startswith("Seçili: ") else None

def run(fixture):
    assert os.environ.get("CI")=="true" and os.environ.get("ANDROID_SERIAL")=="emulator-5554"
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()=="1"
    phone["fresh_two_profiles"]()
    remote="/sdcard/Download/"+fixture.name
    adb("push",str(fixture),remote,timeout=60)
    h["zip_ui"]["exact_fixture_digest"](fixture,remote)
    adb("shell","am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+remote,check=False)
    tap_own("Video dosyası aç")
    h["zip_ui"]["select_downloads_document"](fixture.name)
    until(lambda:h["own_label"]("İlk görüntü alındı · Video boyutu: 640 × 360"),"actual first frame",seconds=45)
    tap_own("Ses ve altyazı seçimi")
    for language in ("en","tr","en"):
        row=phone["dialog_find"](lambda r:audio_row(r,language))
        if not row.startswith("Seçili: "):
            tap_own(row)
        until(lambda:selected(tree(),language),"actual selected audio row "+language,seconds=30)
        other="tr" if language=="en" else "en"
        assert not selected(tree(),other),"both audio rows selected"
        print("Observed selected audio language:",language,flush=True)
    tap_own("Tamam")
    until(lambda:h["own_label"]("İlk görüntü alındı · Video boyutu: 640 × 360"),"rendered playback state retained",seconds=30)
    tap_own("Kapat ve konumu kaydet")
    until(lambda:h["visible"]("Aile profilleri"),"normal player exit")
    print("PASS actual English Turkish English audio selections retain rendered playback",flush=True)

class Checks(unittest.TestCase):
    def test_exact_language_owned_visible_audio_only(self):
        root=ET.Element("hierarchy")
        attrs={"package":PACKAGE,"text":"Seçili: 1 · eng · audio/mp4a-latm · 1 ch","bounds":"[1,1][100,50]"}
        n=ET.SubElement(root,"node",attrs)
        self.assertEqual(selected(root,"en"),attrs["text"])
        self.assertIsNone(audio_row(root,"tr"))
        n.set("text","1 · eng · application/x-subrip")
        self.assertIsNone(audio_row(root,"en"))
        n.set("text",attrs["text"]);n.set("package","other")
        self.assertIsNone(audio_row(root,"en"))
        n.set("package",PACKAGE);n.set("bounds","[0,0][0,0]")
        self.assertIsNone(audio_row(root,"en"))

    def test_duplicates_and_unselected(self):
        root=ET.Element("hierarchy")
        attrs={"package":PACKAGE,"text":"2 · tur · audio/mp4a-latm","bounds":"[1,1][100,50]"}
        ET.SubElement(root,"node",attrs)
        self.assertEqual(audio_row(root,"tr"),attrs["text"])
        self.assertIsNone(selected(root,"tr"))
        ET.SubElement(root,"node",attrs)
        with self.assertRaises(AssertionError):audio_row(root,"tr")

if __name__=="__main__":
    if sys.argv[1:]==["--self-test"]:unittest.main(argv=[sys.argv[0]],verbosity=2)
    elif len(sys.argv)==2:run(Path(sys.argv[1]))
    else:raise SystemExit("Expected synthetic video fixture or --self-test")
