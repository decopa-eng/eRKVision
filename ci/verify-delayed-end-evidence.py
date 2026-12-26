#!/usr/bin/env python3
"""Offline reconciliation of the exact delayed-end instrumentation evidence formats."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import zipfile


CASES = {
    "control": ("delayedTrueWithoutInterventionAdvances", "1", "1", "request-held|natural-end-held|response-released|second-progress"),
    "replay_true": ("delayedTrueAfterReplayDoesNotAdvance", "0", "0", "request-held|natural-end-held|same-item-replay|response-released|first-progress"),
    "replay_false": ("delayedFalseAfterReplayDoesNotClose", "0", "0", "request-held|natural-end-held|same-item-replay|response-released|first-progress"),
    "paused_true": ("delayedTrueAfterReplayThenPauseDoesNotAdvance", "0", "0", "request-held|natural-end-held|same-item-replay|same-item-paused|response-released|paused-unchanged|first-progress"),
    "paused_false": ("delayedFalseAfterReplayThenPauseDoesNotClose", "0", "0", "request-held|natural-end-held|same-item-replay|same-item-paused|response-released|paused-unchanged|first-progress"),
    "release": ("releaseCancelsPendingEndDecision", "0", "1", "request-held|natural-end-held|release|response-offered-after-release|cancelled-no-late-effect"),
    "segments_aba": ("lateFirstVisitSegmentsCannotOverwriteNewVisit", "3", "3", "old-a-held|b-published|new-a-published|old-a-returned|new-a-ask-retained"),
    "segments_release": ("releaseCancelsPendingSegmentLoad", "1", "0", "old-a-held|release|old-a-offered-after-release|cancelled-no-metadata"),
    "outro_pause": ("pausedClosingOutroRetriesOnlyAfterResume", "1", "1", "outro-entered|outro-poll-held|outro-paused|response-released|old-decision-rejected|fresh-poll-advanced"),
    "outro_replace": ("replacedStreamRejectsPendingOutroDecision", "1", "1", "outro-entered|outro-poll-held|replacement-ready|response-released|old-decision-rejected|fresh-poll-advanced"),
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def verify(path, expected_sha256, count, engine="exoplayer"):
    require(engine in ("exoplayer", "mpv"), "unsupported engine")
    require(engine != "mpv" or count == 10, "MPV requires ten-case suite")
    require(count in (3, 6, 10), "unsupported case count")
    digest = hashlib.sha256(Path(path).read_bytes()).hexdigest()
    require(digest == expected_sha256, "archive digest mismatch")
    labels = list(CASES)[:count]
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        require(len(names) == len(set(names)), "duplicate archive entry")
        require(z.testzip() is None, "archive CRC failure")
        def read(name):
            return z.read(name).decode("utf-8")
        runtime = read("runtime.txt")
        events = read("delayed-end-events.txt")
        results = json.loads(read("delayed-end-results.json"))
        require(not read("android-crash.txt").strip(), "nonempty Android crash log")
        records = re.findall(r"(?m)^INSTRUMENTATION_STATUS: test=(\w+)\s*\nINSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$", runtime)
        require(len(records) == count * 2, "incorrect paired status count")
        require(len(re.findall(r"(?m)^INSTRUMENTATION_STATUS_CODE:", runtime)) == count * 2, "extra status records")
        started = []
        for start, finish in zip(records[::2], records[1::2]):
            require(start[1] == "1" and finish == (start[0], "0"), "unmatched start/success pair")
            started.append(start[0])
        require(Counter(started) == Counter(CASES[label][0] for label in labels), "wrong or duplicate test identity")
        require(re.findall(r"(?m)^INSTRUMENTATION_CODE: (-?\d+)\s*$", runtime) == ["-1"], "wrong final instrumentation code")
        require(re.findall(r"(?m)^OK \((\d+) tests\)\s*$", runtime) == [str(count)], "wrong JUnit summary")
        passes = re.findall(r"PASS case=(\w+) natural_end=1 next_transitions=(\d+) stops=(\d+) navigate_back=0", events)
        metadata = re.findall(r"PASS metadata=(\w+) requests=(\d+) returned=(\d+) cancelled=(\d+)", events)
        outros = re.findall(r"PASS outro=(\w+) rejected=(\d+) next_transitions=(\d+) stops=(\d+) natural_end=(\d+)", events)
        require(Counter(passes) == Counter((label, CASES[label][1], CASES[label][2]) for label in labels[:6]), "natural-end markers mismatch")
        require(Counter(metadata) == Counter([("segments_aba", "3", "3", "0"), ("segments_release", "1", "0", "1")] if count == 10 else []), "metadata markers mismatch")
        require(Counter(outros) == Counter([("outro_pause", "1", "1", "1", "0"), ("outro_replace", "1", "1", "1", "0")] if count == 10 else []), "outro markers mismatch")
        require(len(re.findall(r"PASS (?:case|metadata|outro)=", events)) == count, "unexpected PASS marker")
        traces = re.findall(r"TRACE case=(\w+) events=([^\r\n]+)", events)
        require(Counter(traces) == Counter((label, CASES[label][3]) for label in labels), "trace mismatch")
        require(results["cases"] == [list(row) for row in passes], "result JSON natural-end mismatch")
        require(results["traces"] == dict(traces), "result JSON trace mismatch")
        if count == 10:
            require(results["metadata"] == [list(row) for row in metadata], "result JSON metadata mismatch")
            require(results["outros"] == [list(row) for row in outros], "result JSON outro mismatch")
        engines = re.findall(r"ENGINE case=(\w+) backend=(\w+)", events)
        require(len(re.findall(r"ENGINE case=", events)) == len(engines), "malformed engine marker")
        if engine == "mpv" or engines or "engines" in results:
            require(Counter(engines) == Counter((label, engine) for label in labels), "engine markers mismatch")
            require(results.get("engines") == dict(engines), "result JSON engine mismatch")
            engine_evidence = "per-case markers and JSON"
        else:
            engine_evidence = "legacy format; engine identity requires separately pinned source/run"
        for name in ("fixture.sha256", "test-apk.sha256"):
            require(re.fullmatch(r"[0-9a-f]{64}\s+[^\r\n]+\n?", read(name)) is not None, "malformed reported digest: " + name)
        fixture = json.loads(read("fixture.json"))
        streams = fixture["streams"]
        require(len(streams) == 1, "unexpected fixture stream count")
        s = streams[0]
        require((s["codec_name"], s["width"], s["height"], s["pix_fmt"], s["avg_frame_rate"], s["nb_frames"]) == ("h264", 640, 360, "yuv420p", "24/1", "576"), "wrong reported fixture geometry/format")
        require(abs(float(fixture["format"]["duration"]) - 24) <= 0.1, "wrong reported fixture duration")
        return {"expected_engine": engine, "engine_evidence": engine_evidence, "archive_sha256": digest, "unique_entries": len(names), "named_cases": started, "reported_fixture_sha256": read("fixture.sha256").split()[0], "reported_test_apk_sha256": read("test-apk.sha256").split()[0], "limits": "Archive and records verified, not APK or fixture bytes; synthetic port scope only."}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("sha256")
    parser.add_argument("count", type=int, choices=(3, 6, 10))
    parser.add_argument("--engine", choices=("exoplayer", "mpv"), default="exoplayer")
    args = parser.parse_args()
    print(json.dumps(verify(args.archive, args.sha256, args.count, args.engine), indent=2))
