import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from localcast import (Library, RangeError, ResumeStore, decode_id, encode_id, fmt_duration,  # noqa: E402
                       natural_key, pad, parse_range, play_queue, progress_bar, resume_key, text_width)


class RangeTest(unittest.TestCase):
    def test_none(self):
        self.assertIsNone(parse_range(None, 100))
        self.assertIsNone(parse_range("", 100))

    def test_forms(self):
        self.assertEqual(parse_range("bytes=0-99", 1000), (0, 99))
        self.assertEqual(parse_range("bytes=500-", 1000), (500, 999))
        self.assertEqual(parse_range("bytes=-100", 1000), (900, 999))
        self.assertEqual(parse_range("bytes=-5000", 1000), (0, 999))
        self.assertEqual(parse_range("bytes=900-5000", 1000), (900, 999))

    def test_invalid(self):
        for h in ("bytes=1000-", "bytes=5-2", "bytes=-", "bytes=-0", "items=0-1", "bytes=0-1,5-6"):
            with self.assertRaises(RangeError, msg=h):
                parse_range(h, 1000)


class LibraryTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        base = Path(self.tmp.name)
        self.root = base / "share"
        (self.root / "sub").mkdir(parents=True)
        (self.root / "sub" / "a.mp4").write_bytes(b"x")
        (base / "secret.mp4").write_bytes(b"s")
        (self.root / "escape").symlink_to(base / "secret.mp4")
        self.lib = Library([self.root])

    def tearDown(self):
        self.tmp.cleanup()

    def test_roundtrip(self):
        p = self.root.resolve() / "sub" / "a.mp4"
        self.assertEqual(decode_id(encode_id(p)), p)
        self.assertEqual(self.lib.resolve(encode_id(p)), p)

    def test_traversal_rejected(self):
        self.assertIsNone(self.lib.resolve(encode_id(self.root / ".." / "secret.mp4")))
        self.assertIsNone(self.lib.resolve(encode_id(Path("/etc/passwd"))))
        self.assertIsNone(self.lib.resolve(encode_id(self.root / "escape")))  # symlink out of root
        self.assertIsNone(self.lib.resolve("!!not-base64!!"))


class ClientHelpersTest(unittest.TestCase):
    def test_fmt_duration(self):
        self.assertEqual(fmt_duration(0), "0:00")
        self.assertEqual(fmt_duration(18481), "0:18")
        self.assertEqual(fmt_duration(192_000), "3:12")
        self.assertEqual(fmt_duration(5_090_000), "1:24:50")

    def test_progress_bar(self):
        self.assertEqual(progress_bar(0, 1000), "")
        self.assertEqual(progress_bar(65_000, 192_000), "▓▓░░░░ 1:05")

    def test_pad(self):
        self.assertEqual(pad("abc", 5), "abc  ")
        self.assertEqual(text_width("｜ஆ"), 3)            # fullwidth bar = 2, Tamil letter = 1
        self.assertEqual(pad("abcdefgh", 5), "abcd…")
        self.assertEqual(text_width(pad("｜｜｜｜", 5)), 5)

    def test_natural_order_queue(self):
        names = ["Ep10.mkv", "ep2.mkv", "Ep1.mkv", "intro.mp4"]
        self.assertEqual(sorted(names, key=natural_key), ["Ep1.mkv", "ep2.mkv", "Ep10.mkv", "intro.mp4"])
        vids = [{"id": n, "name": n} for n in names]
        self.assertEqual([v["id"] for v in play_queue(vids, "ep2.mkv")], ["ep2.mkv", "Ep10.mkv", "intro.mp4"])
        self.assertEqual([v["id"] for v in play_queue(vids, "intro.mp4")], ["intro.mp4"])  # last: nothing next

    def test_resume_store(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "resume.json"
            st = ResumeStore(path)
            k = resume_key("phone", {"id": "abc", "size": 10})
            self.assertEqual(k, "phone|abc|10")
            st.update(k, 5_000, 100_000)            # under 10 s: not saved
            self.assertEqual(st.get(k), 0)
            st.update(k, 40_000, 100_000)
            self.assertEqual(ResumeStore(path).get(k), 40_000)  # persisted
            st.update(k, 96_000, 100_000)           # >= 95%: cleared
            self.assertEqual(ResumeStore(path).get(k), 0)


if __name__ == "__main__":
    unittest.main()
