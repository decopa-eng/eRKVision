"""Compare exact prior/current five-session samples; no causal performance verdict."""
import json
import runpy
import sys
import unittest
from pathlib import Path

v=runpy.run_path(str(Path(__file__).with_name("verify-resource-retention.py")))
require=v["require"]
PRIOR="b5030ae229b43e1a651d360fb4778ad310463543"
CURRENT="beac360da72c3d2728e6a7fed493432ab8868ad2"
PRIOR_DIGEST="dc2d95e562190a1af8f24db154be40a5218355f4df794fb61dabf9438f9c9ce5"

def compare(old,new):
    require(old["source"]==PRIOR and new["source"]==CURRENT,"source identity")
    require(old["fixture_sha256"]==new["fixture_sha256"],"different fixture bytes")
    require(old["apk_sha256"]!=new["apk_sha256"],"unexpected identical APK")
    require(old["completed_cycles"]==new["completed_cycles"]==5,"cycles")
    return {k:{"prior":a,"current":new["retention"][k],
            "delta_last_minus_first_close":new["retention"][k]["last_minus_first_close"]-a["last_minus_first_close"],
            "delta_last_minus_idle":new["retention"][k]["last_minus_idle"]-a["last_minus_idle"]}
            for k,a in old["retention"].items()}

def run(archive,root):
    old=v["verify"](archive,PRIOR_DIGEST,PRIOR)
    read=lambda n:(root/n).read_text()
    new=v["reconcile"](read,CURRENT,None,prior_source=PRIOR)
    return dict(prior_run=51987304104,current_source=CURRENT,prior_source=PRIOR,
                prior_apk_sha256=old["apk_sha256"],current_apk_sha256=new["apk_sha256"],
                fixture_sha256=old["fixture_sha256"],comparison=compare(old,new),
                limits="One historical versus one current synthetic run on separate hosted environments and rebuilt debug APKs. Differences are descriptive, not causal improvement, physical performance or leak proof.")

class Checks(unittest.TestCase):
    def test_compare(self):
        a=dict(source=PRIOR,fixture_sha256="f",apk_sha256="a",completed_cycles=5,
               retention={"pss_kib":{"last_minus_first_close":12,"last_minus_idle":20}})
        b=dict(a,source=CURRENT,apk_sha256="b",retention={"pss_kib":{"last_minus_first_close":4,"last_minus_idle":10}})
        self.assertEqual(compare(a,b)["pss_kib"]["delta_last_minus_first_close"],-8)
        with self.assertRaises(ValueError):compare(a,dict(b,fixture_sha256="g"))
        with self.assertRaises(ValueError):compare(a,dict(b,source=PRIOR))

if __name__=="__main__":
    if sys.argv[1:]==["--self-test"]:unittest.main(argv=[sys.argv[0]],verbosity=2)
    elif len(sys.argv)==3:print(json.dumps(run(Path(sys.argv[1]),Path(sys.argv[2])),indent=2))
    else:raise SystemExit("Expected prior ZIP and current evidence directory")
