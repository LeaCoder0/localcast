import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from localcast import decode_sub, find_subs, sub_matches  # noqa: E402


class SubsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def touch(self, rel):
        p = self.d / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(b"1")
        return p

    def names(self, video):
        return [(n, m) for _, n, m in find_subs(video)]

    def test_matching(self):
        v = Path("Movie.mkv")
        self.assertTrue(sub_matches(v, "Movie.srt"))
        self.assertTrue(sub_matches(v, "movie.en.srt"))
        self.assertTrue(sub_matches(v, "Movie - English.srt"))
        self.assertFalse(sub_matches(v, "Movie2.srt"))

    def test_matched_only_exact_first(self):
        v = self.touch("Ep1.mkv")
        for f in ("Ep1.fr.srt", "Ep1.srt", "Ep2.srt", "Subs/Ep1/2_English.srt", "Subs/Ep2/1_French.srt", "notes.txt"):
            self.touch(f)
        self.assertEqual(self.names(v), [("Ep1.srt", True), ("Ep1.fr.srt", True), ("Subs/Ep1/2_English.srt", True)])

    def test_fallback_to_folder(self):
        v = self.touch("Movie.mp4")
        for f in ("random.srt", "Subs/x.vtt", "Subs/Other/y.srt"):
            self.touch(f)
        self.assertEqual(self.names(v), [("random.srt", False), ("Subs/x.vtt", False)])

    def test_decode(self):
        self.assertEqual(decode_sub("héllo".encode()), "héllo")
        self.assertEqual(decode_sub(b"\xef\xbb\xbf" + "héllo".encode()), "héllo")
        self.assertEqual(decode_sub(b"\xff\xfe" + "héllo".encode("utf-16-le")), "héllo")
        self.assertEqual(decode_sub("héllo".encode("cp1252")), "héllo")


if __name__ == "__main__":
    unittest.main()
