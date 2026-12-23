package io.github.leacoder0.localcast.protocol

import io.github.leacoder0.localcast.protocol.Subtitles.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitlesTest {
    @Test fun matching() {
        assertTrue(Subtitles.matches("Movie.mkv", "Movie.srt"))
        assertTrue(Subtitles.matches("Movie.mkv", "movie.en.srt"))
        assertTrue(Subtitles.matches("Movie.mkv", "Movie - English.srt"))
        assertTrue(Subtitles.matches("Show S01E02.mp4", "Show S01E02_eng.forced.ass"))
        assertFalse(Subtitles.matches("Show S01E02.mp4", "Show S01E021.srt"))
        assertFalse(Subtitles.matches("Movie.mkv", "Movie2.srt"))
        assertTrue(Subtitles.isExact("mystery.mkv", "Mystery.srt"))
        assertFalse(Subtitles.isExact("mystery.mkv", "mystery.en.srt"))
        assertFalse(Subtitles.isExact("mystery.mkv", "Subs/mystery.srt"))
    }

    @Test fun selectPrefersMatches() {
        val c = listOf(
            Candidate(1, "Ep1.srt"), Candidate(2, "Ep2.srt"), Candidate(3, "Ep1.fr.srt"),
            Candidate(4, "2_English.srt", "Subs/Ep1"), Candidate(5, "1_French.srt", "Subs/Ep2"),
            Candidate(6, "notes.txt"),
        )
        val r = Subtitles.select("Ep1.mkv", c)
        assertEquals(listOf(1, 3, 4), r.map { it.first.item })
        assertTrue(r.all { it.second })
        assertEquals("Subs/Ep1/2_English.srt", r.last().first.displayName)
    }

    @Test fun selectFallsBackToFolder() {
        val c = listOf(Candidate(1, "random.srt"), Candidate(2, "x.vtt", "Subs"), Candidate(3, "y.srt", "Subs/Other"))
        val r = Subtitles.select("Movie.mp4", c)
        assertEquals(listOf(1, 2), r.map { it.first.item })
        assertTrue(r.none { it.second })
    }

    @Test fun tags() {
        assertEquals(Subtitles.Tags("en", false, false), Subtitles.tags("Movie.mkv", "Movie.en.srt"))
        assertEquals(Subtitles.Tags("en", true, false), Subtitles.tags("Movie.mkv", "Movie.eng.forced.srt"))
        assertEquals(Subtitles.Tags("fr", false, false), Subtitles.tags("Movie.mkv", "Subs/Movie/3_French.srt"))
        assertEquals(Subtitles.Tags("de", false, true), Subtitles.tags("Movie.mkv", "Movie.ger.SDH.srt"))
        assertEquals(Subtitles.Tags("ta", false, false), Subtitles.tags("Movie.mkv", "Movie Tamil.srt"))
        assertEquals(Subtitles.Tags("pt", false, false), Subtitles.tags("Movie.mkv", "Movie.pt-BR.srt"))
        assertEquals(Subtitles.Tags("hi", false, false), Subtitles.tags("Movie.mkv", "Movie.hin.srt"))
        // Unrelated / long file names: two-letter tags are not languages, names and 3-letter codes are.
        assertEquals(null, Subtitles.tags("Trip", "Trip.2026.1080p.camera.two.H.264-FO.srt").language)
        assertEquals("en", Subtitles.tags("Other.mkv", "Trip.2026.edited-English-en.srt").language)
        assertEquals("fr", Subtitles.tags("Other.mkv", "2_fre.srt").language)
        // The video name itself never counts ("It" / "No Way Home" are titles, not languages).
        assertEquals(Subtitles.Tags(null, false, false), Subtitles.tags("It.mkv", "It.srt"))
        assertEquals(Subtitles.Tags(null, false, false), Subtitles.tags("No Way Home.mkv", "No Way Home.srt"))
    }

    @Test fun preferred() {
        fun e(name: String, matched: Boolean = true) = SubtitleEntry(name, name, "srt", matched)
        assertEquals("mystery.srt", Subtitles.preferred("mystery.mkv", listOf(e("mystery.en.srt"), e("mystery.srt")), "en")?.name)
        assertEquals("M.en.srt", Subtitles.preferred("M.mkv", listOf(e("M.fr.srt"), e("M.en.srt")), "en")?.name)
        assertEquals("M.fr.srt", Subtitles.preferred("M.mkv", listOf(e("M.fr.srt"), e("M.en.forced.srt")), "en")?.name)
        assertEquals(null, Subtitles.preferred("M.mkv", listOf(e("other.srt", matched = false)), "en"))
    }

    @Test fun decode() {
        assertEquals("héllo", Subtitles.decode("héllo".toByteArray(Charsets.UTF_8)))
        assertEquals("héllo", Subtitles.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "héllo".toByteArray()))
        assertEquals("héllo", Subtitles.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "héllo".toByteArray(Charsets.UTF_16LE)))
        assertEquals("héllo", Subtitles.decode("héllo".toByteArray(charset("windows-1252"))))
    }

    @Test fun mime() {
        assertEquals("application/x-subrip", Subtitles.mimeType("srt"))
        assertEquals("text/vtt", Subtitles.mimeType("VTT"))
        assertEquals("text/x-ssa", Subtitles.mimeType("ass"))
    }
}
