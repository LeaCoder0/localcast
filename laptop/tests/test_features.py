import os
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import features as F  # noqa: E402
from localcast import is_video  # noqa: E402


class HelpersTest(unittest.TestCase):
    def test_args(self):
        self.assertEqual(F.int_arg(None, 5), 5)
        self.assertEqual(F.int_arg("", 5), 5)
        self.assertEqual(F.int_arg("x", 5), 5)
        self.assertEqual(F.int_arg("7", 5), 7)
        self.assertEqual(F.clamp(9999, F.FRAME_W_MIN, F.FRAME_W_MAX), F.FRAME_W_MAX)
        self.assertEqual(F.clamp(1, F.FRAME_W_MIN, F.FRAME_W_MAX), F.FRAME_W_MIN)

    def test_frame_bucket(self):
        self.assertEqual(F.frame_bucket(0), 0)
        self.assertEqual(F.frame_bucket(9_999), 0)
        self.assertEqual(F.frame_bucket(10_000), 10_000)
        self.assertEqual(F.frame_bucket(-5), 0)

    def test_is_image(self):
        self.assertTrue(F.is_image(Path("a/IMG_1.JPG")))
        self.assertTrue(F.is_image(Path("x.heic")))
        self.assertFalse(F.is_image(Path("x.mkv")))

    def test_parse_chapters(self):
        raw = '{"chapters":[{"start_time":"0.000","end_time":"15.000","tags":{"title":"Intro"}},' \
              '{"start_time":"15.000","end_time":"40.5"},{"bad":1}]}'
        self.assertEqual(F.parse_chapters(raw), [
            {"title": "Intro", "startMs": 0, "endMs": 15000},
            {"title": "Chapter 2", "startMs": 15000, "endMs": 40500},
        ])
        self.assertEqual(F.parse_chapters(""), [])
        self.assertEqual(F.parse_chapters("not json"), [])

    def test_hls_names(self):
        ok = ["index.m3u8", "seg_00000.ts", "seg_12345.ts"]
        bad = ["../x.ts", "seg_1.ts", "ffmpeg.log", "done", "seg_00000.ts/../../etc"]
        self.assertTrue(all(F.HLS_SEGMENT_RE.match(n) for n in ok))
        self.assertFalse(any(F.HLS_SEGMENT_RE.match(n) for n in bad))


class IndexTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name) / "Videos"
        for rel, age in [("Camera/VID_001.mp4", 300), ("Camera/Trip Day2.MKV", 100), ("old/trip-day1.mkv", 500),
                         (".hidden/trip_secret.mp4", 1), ("Camera/.trip_dot.mp4", 1), ("Camera/notes.txt", 1)]:
            p = self.root / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(b"x")
            t = time.time() - age
            os.utime(p, (t, t))
        self.index = F.Index([self.root], is_video)

    def tearDown(self):
        self.tmp.cleanup()

    def test_search_case_insensitive_skips_hidden(self):
        names = [p.name for p in self.index.search("TRIP", 50)]
        self.assertEqual(names, ["Trip Day2.MKV", "trip-day1.mkv"])  # newest first, dot entries skipped
        self.assertEqual(self.index.search("nomatch", 50), [])
        self.assertEqual(len(self.index.search("trip", 1)), 1)

    def test_recent_order(self):
        self.assertEqual([p.name for p in self.index.recent(10)], ["Trip Day2.MKV", "VID_001.mp4", "trip-day1.mkv"])

    def test_folder_path(self):
        self.assertEqual(F.folder_path(self.root / "Camera" / "VID_001.mp4", [self.root]), "Videos/Camera")
        self.assertEqual(F.folder_path(self.root / "a.mp4", [self.root]), "Videos")

    def test_background_refresh(self):
        self.index.max_age_s = 0
        self.index.snapshot()
        (self.root / "Camera" / "new.mp4").write_bytes(b"x")
        self.index.snapshot()  # stale -> refresh kicked off in background
        for _ in range(50):
            if any(p.name == "new.mp4" for p in self.index.recent(10)):
                break
            time.sleep(0.05)
        self.assertIn("new.mp4", [p.name for p in self.index.recent(10)])


if __name__ == "__main__":
    unittest.main()
