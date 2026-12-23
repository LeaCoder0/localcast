package io.github.leacoder0.localcast.tv

import io.github.leacoder0.localcast.tv.data.TrackChoice
import io.github.leacoder0.localcast.tv.data.TrackLogic
import io.github.leacoder0.localcast.tv.data.TrackOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackLogicTest {
    private val eng = TrackOption(0, "eng", "English", "audio/mp4a-latm", 2)
    private val tam = TrackOption(1, "tam", "Tamil", "audio/mp4a-latm", 6)

    @Test fun languageNames() {
        assertEquals("English", TrackLogic.languageName("eng"))
        assertEquals("Tamil", TrackLogic.languageName("tam"))
        assertEquals("French", TrackLogic.languageName("fr"))
        assertNull(TrackLogic.languageName("und"))
        assertNull(TrackLogic.languageName(null))
    }

    @Test fun audioLabels() {
        assertEquals("English · Stereo · AAC", TrackLogic.audioLabel(eng))
        assertEquals("Tamil · 5.1 · AAC", TrackLogic.audioLabel(tam))
        assertEquals("English (Commentary) · Stereo · Dolby Digital",
            TrackLogic.audioLabel(TrackOption(2, "en", "Commentary", "audio/ac3", 2)))
        assertEquals("Track 4 · Mono", TrackLogic.audioLabel(TrackOption(3, null, null, null, 1)))
        assertEquals("Director cut · 7.1 · DTS", TrackLogic.audioLabel(TrackOption(0, "und", "Director cut", "audio/vnd.dts", 8)))
    }

    @Test fun subtitleLabels() {
        assertEquals("French · Forced", TrackLogic.subtitleLabel(TrackOption(1, "fre", null, "application/x-subrip", forced = true)))
        assertEquals("English", TrackLogic.subtitleLabel(TrackOption(0, "eng", null, "application/x-subrip")))
    }

    @Test fun choiceRoundTrip() {
        val c = TrackLogic.choiceFor(tam)
        assertEquals(c, TrackChoice.decode(c.encode()))
        assertEquals(TrackChoice.OFF, TrackChoice.decode("off"))
        assertTrue(TrackChoice.decode("off")!!.off)
        assertNull(TrackChoice.decode("garbage"))
        assertEquals(TrackChoice(null, 2), TrackChoice.decode("|2"))
    }

    @Test fun pickPrefersLanguage() {
        // Next episode lists Tamil first: language wins over the ordinal.
        val next = listOf(tam.copy(ordinal = 0), eng.copy(ordinal = 1))
        assertEquals(0, TrackLogic.pick(TrackChoice("tam", 1), next)!!.ordinal)
    }

    @Test fun pickSameLanguageKeepsOrdinal() {
        val twoEnglish = listOf(eng, eng.copy(ordinal = 1, label = "Commentary"))
        assertEquals(1, TrackLogic.pick(TrackChoice("eng", 1), twoEnglish)!!.ordinal)
    }

    @Test fun pickFallsBackToOrdinal() {
        val undetermined = listOf(TrackOption(0, null, null, null), TrackOption(1, null, null, null))
        assertEquals(1, TrackLogic.pick(TrackChoice("tam", 1), undetermined)!!.ordinal)
        assertNull(TrackLogic.pick(TrackChoice("tam", 5), undetermined))
        assertNull(TrackLogic.pick(TrackChoice.OFF, undetermined))
    }
}

class TrackTitleNoiseTest {
    @Test fun websiteTitlesDropped() {
        val eac3 = TrackOption(0, "tam", "www.example.com - [Track 1]", "audio/eac3", 6, supported = false)
        val aac = TrackOption(1, "tam", "www.example.com - [Track 2]", "audio/mp4a-latm", 2)
        assertEquals("Tamil · 5.1 · Dolby Digital+", TrackLogic.audioLabel(eac3))
        assertEquals("Tamil · Stereo · AAC", TrackLogic.audioLabel(aac))
        assertEquals("English", TrackLogic.subtitleLabel(TrackOption(0, "eng", "www.example.com", "application/x-subrip")))
    }

    @Test fun pickSkipsUnsupported() {
        val eac3 = TrackOption(0, "tam", null, "audio/eac3", 6, supported = false)
        val aac = TrackOption(1, "tam", null, "audio/mp4a-latm", 2)
        assertEquals(1, TrackLogic.pick(TrackChoice("tam", 0), listOf(eac3, aac))!!.ordinal)
    }
}

class TrackPickLanguageTest {
    @Test fun otherKnownLanguageIsNotPickedByOrdinal() {
        val tamilSubs = listOf(TrackOption(0, "tam", null, "application/x-subrip"))
        assertNull(TrackLogic.pick(TrackChoice("en", 0), tamilSubs))
        // Undetermined language: ordinal fallback still applies.
        assertEquals(0, TrackLogic.pick(TrackChoice("en", 0), listOf(TrackOption(0, "und", null, null)))!!.ordinal)
    }
}
