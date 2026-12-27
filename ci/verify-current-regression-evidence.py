"""Reproduce revision 386's exact-source offline/live evidence without network or extraction."""
import argparse
import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET
import zipfile

SOURCE = "365062d721ccdc7f75df9c9f48d720ac64158376"
TREE = "709cd5045e55d6dcee65c66e468f977b6c49ba88"
OFFLINE_HASH = "b3921c5b56c57f2b7ddd12cba24e3d8d1d432dbb72aa3c386ab3cd3a283c9c9b"
LIVE_HASH = "5567269ae00896371558568a2c365ed3b2ce9cc4f15447cd9e8300c7453ad2d6"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verified_zip(path, size, digest, entries):
    require(path.stat().st_size == size, f"Unexpected archive size: {path}")
    require(hashlib.sha256(path.read_bytes()).hexdigest() == digest, f"SHA256 mismatch: {path}")
    z = zipfile.ZipFile(path)
    try:
        names = z.namelist()
        require(len(names) == len(set(names)) == entries, "ZIP entry count or identity mismatch")
        require(z.testzip() is None, "ZIP CRC failure")
        return z
    except Exception:
        z.close()
        raise


def verify(offline, live):
    with verified_zip(offline, 585486, OFFLINE_HASH, 442) as z:
        report = json.loads(z.read("evidence/results.json"))
        require(z.read("evidence/source.txt").decode().split() == [SOURCE, TREE], "Offline source/tree mismatch")
        require(report["source"] == SOURCE and report["errors"] == [], "Offline report rejected")
        require(len(report["suites"]) == report["suite_count"] == 13, "Suite count mismatch")
        all_ids, passed, skipped, seen_xml, seen_suites = set(), set(), set(), set(), set()
        executions = passed_executions = 0
        for suite in report["suites"]:
            module, task = suite["module"], suite["task"]
            require((module, task) not in seen_suites, "Repeated suite")
            seen_suites.add((module, task))
            prefix = f"project/upstream/ephyra/{module}/build/test-results/{task}/"
            paths = [n for n in z.namelist() if n.startswith(prefix) and n.endswith(".xml")]
            require(len(paths) == suite["xml_files"] and not seen_xml.intersection(paths), "XML inventory mismatch")
            seen_xml.update(paths)
            identities, ok, omitted = set(), set(), set()
            for name in paths:
                for case in ET.fromstring(z.read(name)).findall("testcase"):
                    identity = (case.get("classname"), case.get("name"))
                    require(all(identity) and identity not in identities, "Invalid or repeated case identity")
                    identities.add(identity)
                    require(case.find("failure") is None and case.find("error") is None, "Failed case")
                    (omitted if case.find("skipped") is not None else ok).add(identity)
            require(identities == {tuple(i) for i in suite["identities"]}, "Suite identity mismatch")
            require(len(identities) == suite["executions"] == suite["distinct"], "Suite case count mismatch")
            require(len(ok) == suite["passed"] and suite["outcomes"] == {"failure": 0, "error": 0, "skipped": len(omitted)}, "Suite outcome mismatch")
            require(not suite["missing_required"], "Required test missing")
            require(not omitted or module == "server/jellyfin", "Unexpected skipped module")
            executions += len(identities)
            passed_executions += len(ok)
            all_ids.update((module, *i) for i in identities)
            passed.update((module, *i) for i in ok)
            skipped.update((module, *i) for i in omitted)
        require(seen_xml == {n for n in z.namelist() if n.endswith(".xml")}, "Unaccounted XML")
        reasons = {("server/jellyfin", r["classname"], r["name"]): r["reason"] for r in report["expected_offline_skips"]}
        require(set(reasons) == skipped and not passed.intersection(skipped), "Skip identity mismatch")
        live_only = {i for i, reason in reasons.items() if reason == "live_fixture_required"}
        inapplicable = {i for i, reason in reasons.items() if reason == "capability_not_applicable"}
        require(len(live_only) == 2 and len(inapplicable) == 11 and len(skipped) == 13, "Skip classification mismatch")
        require(executions == report["executions"] == 3169 and passed_executions == 3156, "Execution count mismatch")
        require(len(all_ids) == report["distinct_identities"] == 3107 and len(passed) == report["passed_distinct_identities"] == 3094, "Distinct count mismatch")
    with verified_zip(live, 964, LIVE_HASH, 4) as z:
        report = json.loads(z.read("results.json"))
        require(z.read("source.txt").decode().split() == [SOURCE, TREE], "Live source/tree mismatch")
        require(report["source"] == SOURCE and all(report[k] == 0 for k in ("failures", "errors", "skipped")), "Live verdict rejected")
        require(z.read("server-version.txt").decode().strip() == "12.4.0", "Live server version mismatch")
        require(z.read("server-image.txt").decode().strip() == "jellyfin/jellyfin@sha256:fea863d0cd9ec445985d9c75fc6ed64e38a1d2766cf0c250a33d553f4fc1b771", "Live image mismatch")
        live_passed = {("server/jellyfin", c, n + "()") for c, n in report["passed"].items()}
        require(live_passed == live_only and not passed.intersection(live_passed), "Live identity mismatch")
    return {"source": SOURCE, "tree": TREE, "offline_passed_executions": passed_executions,
            "offline_passed_distinct": len(passed), "live_additional_distinct": len(live_passed),
            "combined_passed_distinct": len(passed | live_passed), "inapplicable": len(inapplicable),
            "scope": "Pinned revision 386 evidence; raw offline XML and sanitized live verdict, not a new test execution."}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("offline", type=Path)
    parser.add_argument("live", type=Path)
    args = parser.parse_args()
    print(json.dumps(verify(args.offline, args.live), indent=2))


if __name__ == "__main__":
    main()
