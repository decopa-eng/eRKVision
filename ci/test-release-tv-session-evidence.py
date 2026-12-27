"""Offline tests of the actual prepared optimized-TV helper, without adb."""
import os
from pathlib import Path
import runpy
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
PACKAGE = "com.decopa.erkvision"
STAGE_CLEAR = ("logcat", "-b", "main", "-c")
CRASH_READ = ("logcat", "-b", "crash", "-d")
CAPTURE = ("logcat", "-b", "main", "-d", "-v", "raw", "--pid=42",
           "-s", "eRKVISION.VideoEvidence:I", "*:S")


class MockAdb:
    def __init__(self):
        self.calls = []
        self.crash = ""
        self.raw = ""
        self.pid = "42"

    def __call__(self, *args):
        self.calls.append(args)
        if args == ("shell", "getprop", "ro.kernel.qemu"):
            value = "1"
        elif args == ("shell", "pidof", PACKAGE):
            value = self.pid
        elif args == CRASH_READ:
            value = self.crash
        elif args == STAGE_CLEAR:
            self.raw = ""
            value = ""
        elif args == CAPTURE:
            value = self.raw
        else:
            raise AssertionError(f"unexpected mock command: {args}")
        return SimpleNamespace(stdout=value)


class PreparedReleaseEvidenceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.prepared = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.prepared.cleanup)
        target = Path(cls.prepared.name) / "helpers"
        helper = runpy.run_path(str(HERE / "release-tv-upgrade-session-evidence-smoke.py"))
        helper["prepare"](HERE, target)
        cls.stage_class = runpy.run_path(str(target / "jellyfin-decoder-evidence.py"))["StageEvidence"]

    def setUp(self):
        env = patch.dict(os.environ, {"CI": "true", "ANDROID_SERIAL": "emulator-5554"})
        env.start()
        self.addCleanup(env.stop)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name)
        self.adb = MockAdb()
        self.stage = type(self).stage_class(self.adb, PACKAGE, "tv", self.path)

    def test_existing_crash_denies_stage_before_any_clear(self):
        self.adb.crash = "synthetic crash record"
        with self.assertRaisesRegex(AssertionError, "Unexpected crash before decoder stage"):
            self.stage.begin(1280, 720)
        self.assertIsNone(self.stage.stage)
        self.assertNotIn(STAGE_CLEAR, self.adb.calls)
        self.assertEqual((self.path / "tv-1280x720-prestage-crash.txt").read_text(), self.adb.crash)

    def test_two_stages_clear_only_main_and_keep_crash_evidence(self):
        def until(predicate, label, seconds):
            self.assertEqual(seconds, 30)
            return predicate()
        for w, h in ((1280, 720), (640, 360)):
            size = f"{w}x{h}"
            self.adb.raw = "previous stage"
            self.stage.begin(w, h)
            self.assertEqual(self.adb.raw, "")
            self.assertEqual((self.path / f"tv-{size}-prestage-crash.txt").read_text(), "")
            self.adb.raw = "\n".join(("decoder_initialized name=c2.android.avc.decoder",
                "decoder_input size=" + size, "reported_video_size size=" + size, "first_frame_observed"))
            result = self.stage.finish(w, h, "DirectPlay", until)
            self.assertTrue(result["first_frame_observed"])
            self.assertEqual((self.path / f"tv-{size}-decoder.txt").read_text(), self.adb.raw)
        self.stage.assert_complete()
        self.assertEqual(self.adb.calls.count(STAGE_CLEAR), 2)
        self.assertEqual(self.adb.calls.count(CRASH_READ), 2)
        self.assertEqual(self.adb.calls.count(CAPTURE), 2)

    def test_crash_between_stages_is_not_erased(self):
        self.stage.begin(1280, 720)
        self.adb.raw = "\n".join(("decoder_initialized name=c2.android.avc.decoder",
            "decoder_input size=1280x720", "reported_video_size size=1280x720", "first_frame_observed"))
        self.stage.finish(1280, 720, "DirectPlay", lambda f, *_: f())
        self.adb.crash = "synthetic interstage crash"
        with self.assertRaisesRegex(AssertionError, "Unexpected crash before decoder stage"):
            self.stage.begin(640, 360)
        self.assertEqual(self.adb.calls.count(STAGE_CLEAR), 1)
        self.assertEqual((self.path / "tv-640x360-prestage-crash.txt").read_text(), self.adb.crash)

    def test_foreign_package_and_ambiguous_pid_never_clear(self):
        with self.assertRaises(AssertionError):
            type(self).stage_class(self.adb, "foreign", "tv", self.path)
        self.adb.pid = "42 43"
        with self.assertRaises(AssertionError):
            self.stage.begin(1280, 720)
        self.assertNotIn(STAGE_CLEAR, self.adb.calls)

    def test_capture_rejects_replaced_process(self):
        self.stage.begin(1280, 720)
        self.adb.pid = "43"
        with self.assertRaises(AssertionError):
            self.stage.observe()
        self.assertNotIn(CAPTURE, self.adb.calls)


if __name__ == "__main__":
    unittest.main(verbosity=2)
