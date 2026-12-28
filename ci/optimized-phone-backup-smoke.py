"""UI-only duplicate-key backup admission in one fresh optimized phone APK.

No run-as, private-file read, credentials, live service or app-data reset.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import tempfile
import xml.etree.ElementTree as ET

PACKAGE = "com.decopa.erkvision"
RESTORE = "Profil yedeğini yükle"
EXPORT = "Profil yedeği al"
ERROR = "Profil işlemi başarısız. Mevcut kayıtlar otomatik silinmedi."
RESTORED = "Profil yedeği yüklendi. Videoları yeniden seçmeniz gerekir."
EXPORTED = "Profil yedeği kaydedildi."
TITLE = "Synthetic Backup Movie"
VALID = {"schemaVersion": 1, "profiles": [{"id": "backup-one", "name": "BackupOne"},
    {"id": "backup-two", "name": "BackupTwo"}], "activeId": "backup-one",
    "viewing": [{"profileId": "backup-one", "media": {"provider": "local-document", "item": "a"*64},
                 "positionMs": 4000, "favorite": True, "displayTitle": TITLE}]}

def fixtures():
    clean = json.dumps(VALID, separators=(",", ":"))
    root = clean.replace('"schemaVersion":1', '"schemaVersion":1,"schemaVersion":1', 1)
    nested = clean.replace('"name":"BackupOne"', r'"name":"BackupOne","na\u006de":"BackupOne"', 1)
    assert root != clean and nested != clean
    # Both invalid cases otherwise decode to the exact same valid household.
    assert json.loads(root) == json.loads(nested) == json.loads(clean) == VALID
    return {"erkvision-duplicate-root.json": root, "erkvision-duplicate-nested.json": nested,
            "erkvision-valid-restore.json": clean}

def main(helper, report):
    assert os.environ.get("CI") == "true" and os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    h = runpy.run_path(str(helper))
    assert h["PACKAGE"] == PACKAGE
    adb, tree, until, tap = (h[k] for k in ("adb", "tree", "until", "tap"))
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip() == "1"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip() == "35"
    assert adb("shell","getprop","ro.product.cpu.abi").stdout.strip() == "x86_64"
    assert adb("shell","pm","path",PACKAGE).stdout.startswith("package:")
    report.parent.mkdir(parents=True, exist_ok=True)
    def show(label):
        h["reveal_household_text"](label, "owned " + label)
    def wait(label):
        until(lambda: h["own_visible_text"](tree(),label), "owned " + label, seconds=45)
    def save_tree(name):
        root = until(tree, name)
        assert any(n.get("package") == PACKAGE for n in root.iter("node"))
        report.with_name(name+".xml").write_bytes(ET.tostring(root,encoding="utf-8"))
    def choose(name):
        tap(RESTORE)
        until(h["document_picker_visible"], "real Android restore picker")
        if not h["visible"](name):
            h["open_downloads"]()
        tap(name, scroll=False)
    def empty():
        # Restore is enabled only for an empty household, not merely a visible label.
        show(RESTORE)
        until(lambda: h["find_target"](r, RESTORE) if (r:=tree()) is not None else None,
              "enabled restore on empty household")
    adb("shell","mkdir","-p","/sdcard/Download")
    with tempfile.TemporaryDirectory() as directory:
        for name, raw in fixtures().items():
            local=Path(directory,name)
            local.write_text(raw,encoding="utf-8")
            remote="/sdcard/Download/"+name
            adb("push",str(local),remote)
            adb("shell","am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                "-d","file://"+remote,check=False)
    h["launch"]()
    empty()
    for name in ("erkvision-duplicate-root.json","erkvision-duplicate-nested.json"):
        choose(name)
        wait(ERROR)
        save_tree(name.removesuffix(".json")+"-rejected")
        empty()
        print("PASS rejected "+name+" with empty household preserved",flush=True)
    choose("erkvision-valid-restore.json")
    wait(RESTORED)
    show("Seçili: BackupOne")
    show("BackupTwo")
    show("Favoriler: 1 · İzleme kayıtları: 1")
    save_tree("valid-restored")
    print("PASS valid backup restored with selected profile and favorite record",flush=True)
    adb("shell","am","force-stop",PACKAGE)
    h["launch"]()
    show("Seçili: BackupOne")
    show("BackupTwo")
    show("Favoriler: 1 · İzleme kayıtları: 1")
    tap(EXPORT)
    wait("Yedek şifrelenmemiş JSON dosyasıdır; profil ve video adları ile izleme bilgilerini içerir. Güvenli bir konuma kaydedin. Medya dosyaları ve erişim izinleri taşınmaz.")
    tap(EXPORT,scroll=False)
    until(h["document_picker_visible"],"real Android export picker")
    h["open_downloads"]()
    pos=until(lambda:h["picker_save_target"](tree()),"DocumentsUI SAVE button",seconds=40)
    adb("shell","input","tap",str(pos[0]),str(pos[1]))
    wait(EXPORTED)
    raw=adb("exec-out","cat","/sdcard/Download/erkvision-household.json").stdout.encode("utf-8")
    exported=json.loads(raw)
    assert type(exported["schemaVersion"]) is int and exported["schemaVersion"]==1
    assert h["normalize_backup"](exported)==h["normalize_backup"](VALID)
    assert len(exported["viewing"])==1 and not exported["viewing"][0].get("reopenAllowed",False)
    report.with_name("portable-export.json").write_bytes(raw)
    save_tree("restart-export")
    print("PASS restart and portable re-export preserve exact synthetic household",flush=True)
    report.write_text(json.dumps({"duplicate_root_rejected":True,"duplicate_escaped_nested_rejected":True,
        "valid_restore":True,"restart_export":True,"profiles":2,"records":1,
        "export_sha256":hashlib.sha256(raw).hexdigest()},indent=2)+"\n")

if __name__ == "__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--helper",type=Path)
    p.add_argument("--report",type=Path)
    a=p.parse_args()
    if a.self_test:
        assert len(fixtures())==3
        print("PASS duplicate fixtures have identical ordinary JSON semantics")
    else:
        assert a.helper and a.report
        main(a.helper,a.report)
