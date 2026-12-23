package io.github.leacoder0.localcast.tv

import io.github.leacoder0.localcast.tv.data.SeekLogic
import io.github.leacoder0.localcast.tv.data.SeekLogic.STEP_MS
import org.junit.Assert.assertEquals
import org.junit.Test

class SeekLogicTest {
    private val dur = 60_000L

    @Test fun singlePressFromPlayback() = assertEquals(25_000L, SeekLogic.target(15_000, null, 0, STEP_MS, dur))

    @Test fun threeQuickPressesAddUp() {
        // Playback position lags (still 15 s) while the seeks are in flight.
        val t1 = SeekLogic.target(15_000, null, 0, STEP_MS, dur)
        val t2 = SeekLogic.target(15_000, t1, 300, STEP_MS, dur)
        val t3 = SeekLogic.target(15_000, t2, 300, STEP_MS, dur)
        assertEquals(45_000L, t3)
    }

    @Test fun slowPressStartsFromPlayback() =
        assertEquals(40_000L, SeekLogic.target(30_000, 55_000, SeekLogic.ACCUMULATE_WINDOW_MS, STEP_MS, dur))

    @Test fun backwardAccumulates() {
        val t1 = SeekLogic.target(35_000, null, 0, -STEP_MS, dur)
        assertEquals(15_000L, SeekLogic.target(35_000, t1, 200, -STEP_MS, dur))
    }

    @Test fun clampsToZero() = assertEquals(0L, SeekLogic.target(4_000, null, 0, -STEP_MS, dur))

    @Test fun clampsToDuration() {
        assertEquals(dur, SeekLogic.target(55_000, null, 0, STEP_MS, dur))
        assertEquals(dur, SeekLogic.target(55_000, dur, 100, STEP_MS, dur))
    }

    @Test fun unknownDurationOnlyClampsBelow() = assertEquals(70_000L, SeekLogic.target(60_000, null, 0, STEP_MS, 0))
}
