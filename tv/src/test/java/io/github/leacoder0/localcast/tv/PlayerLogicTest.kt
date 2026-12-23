package io.github.leacoder0.localcast.tv

import io.github.leacoder0.localcast.protocol.Chapter
import io.github.leacoder0.localcast.tv.data.ChapterLogic
import io.github.leacoder0.localcast.tv.data.ConvertLogic
import io.github.leacoder0.localcast.tv.data.FramePreview
import io.github.leacoder0.localcast.tv.data.SleepMode
import io.github.leacoder0.localcast.tv.data.SleepTimer
import io.github.leacoder0.localcast.tv.data.Speeds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedTest {
    @Test fun labels() {
        assertEquals(listOf("0.5×", "0.75×", "1×", "1.25×", "1.5×", "2×"), Speeds.ALL.map { Speeds.label(it) })
    }
}

class ChapterLogicTest {
    private val ch = listOf(Chapter("Intro", 0, 15_000), Chapter("Part 1", 15_000, 45_000), Chapter("Credits", 45_000, 60_000))

    @Test fun introTitles() {
        listOf("Intro", "INTRODUCTION", "Opening", "OP", "op 1", "Episode intro").forEach { assertTrue(it, ChapterLogic.isIntro(it)) }
        listOf("Part 1", "Option", "Operation", "Introspection", "Credits").forEach { assertFalse(it, ChapterLogic.isIntro(it)) }
    }

    @Test fun indexAndIntro() {
        assertEquals(0, ChapterLogic.introAt(ch, 3_000, 60_000))
        assertEquals(-1, ChapterLogic.introAt(ch, 20_000, 60_000))
        assertEquals(1, ChapterLogic.indexAt(ch, 15_000, 60_000))
        assertEquals(2, ChapterLogic.indexAt(ch, 59_999, 60_000))
        assertEquals(-1, ChapterLogic.indexAt(ch, 60_000, 60_000))
    }

    @Test fun endFallsBackToNextStartThenDuration() {
        val noEnds = listOf(Chapter("Opening", 0), Chapter("Main", 90_000))
        assertEquals(90_000, ChapterLogic.endOf(noEnds, 0, 600_000))
        assertEquals(600_000, ChapterLogic.endOf(noEnds, 1, 600_000))
    }

    @Test fun skipWindowIsEightSecondsOrChapterEnd() {
        assertTrue(ChapterLogic.skipVisible(0, 0, 15_000))
        assertTrue(ChapterLogic.skipVisible(0, 7_999, 15_000))
        assertFalse(ChapterLogic.skipVisible(0, 8_000, 15_000))
        // Entered (e.g. resumed) late in the intro: hides at the chapter end.
        assertTrue(ChapterLogic.skipVisible(12_000, 14_000, 15_000))
        assertFalse(ChapterLogic.skipVisible(12_000, 15_000, 15_000))
    }
}

class FramePreviewTest {
    @Test fun urlRoundsToSeconds() {
        assertEquals("http://h:1/frame/abc?t=13000&w=320", FramePreview.url("http://h:1", "abc", 12_600))
        assertEquals(0L, FramePreview.roundedT(-5))
        assertEquals(10_000L, FramePreview.roundedT(10_499))
    }
}

class ConvertLogicTest {
    @Test fun resumesOnlyWhenConverted() {
        assertEquals(30_000L, ConvertLogic.startAt(30_000, 40_000))
        assertEquals(0L, ConvertLogic.startAt(30_000, 32_000))
        assertEquals(0L, ConvertLogic.startAt(0, 60_000))
    }
}

class SleepTimerTest {
    @Test fun timedModes() {
        val t = SleepTimer.start(SleepMode.MIN_30, 1_000)
        assertEquals(30 * 60_000L, t.remainingMs(1_000))
        assertFalse(t.firesNow(1_000 + 30 * 60_000L - 1, false))
        assertTrue(t.firesNow(1_000 + 30 * 60_000L, false))
        assertEquals(0L, t.remainingMs(10_000_000))
        assertFalse(t.blocksAutoNext)
    }

    @Test fun endOfVideo() {
        val t = SleepTimer.start(SleepMode.END_OF_VIDEO, 0)
        assertNull(t.remainingMs(0))
        assertFalse(t.firesNow(999_999_999, false))
        assertTrue(t.firesNow(0, true))
        assertTrue(t.blocksAutoNext)
    }

    @Test fun off() {
        val t = SleepTimer.start(SleepMode.OFF, 0)
        assertFalse(t.active)
        assertFalse(t.firesNow(Long.MAX_VALUE, true))
    }

    @Test fun exitAfterSixtySecondsWithoutInput() {
        val t = SleepTimer()
        assertFalse(t.shouldExit(firedAtMs = 0, lastInputMs = 0, nowMs = 59_999))
        assertTrue(t.shouldExit(firedAtMs = 0, lastInputMs = 0, nowMs = 60_000))
        // A key press restarts the 60 s.
        assertFalse(t.shouldExit(firedAtMs = 0, lastInputMs = 30_000, nowMs = 60_000))
        assertTrue(t.shouldExit(firedAtMs = 0, lastInputMs = 30_000, nowMs = 90_000))
    }

    @Test fun debugChoiceOnlyInDebug() {
        assertTrue(SleepMode.DEBUG_1 in SleepMode.choices(debug = true))
        assertFalse(SleepMode.DEBUG_1 in SleepMode.choices(debug = false))
    }
}
