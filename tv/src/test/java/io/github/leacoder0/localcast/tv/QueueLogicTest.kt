package io.github.leacoder0.localcast.tv

import io.github.leacoder0.localcast.tv.data.QueueItem
import io.github.leacoder0.localcast.tv.data.QueueLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NaturalOrderTest {
    private fun sort(vararg s: String) = s.sortedWith(QueueLogic.naturalOrder)

    @Test fun numbersCompareAsNumbers() =
        assertEquals(listOf("E1", "E2", "E9", "E10", "E11"), sort("E10", "E2", "E11", "E1", "E9"))

    @Test fun caseIgnored() = assertEquals(listOf("a2", "B1", "c3"), sort("c3", "B1", "a2"))

    @Test fun mixedCaseNumbers() =
        assertEquals(listOf("show e2.webm", "Show E3.webm", "show E10.webm"), sort("show E10.webm", "Show E3.webm", "show e2.webm"))

    @Test fun leadingZerosAndPrefix() {
        assertEquals(listOf("ep1", "ep01", "ep2"), sort("ep2", "ep01", "ep1"))
        assertEquals(listOf("clip", "clip 2"), sort("clip 2", "clip"))
    }

    @Test fun hugeNumbersDontOverflow() =
        assertEquals(listOf("x99999999999999999999", "x100000000000000000000"), sort("x100000000000000000000", "x99999999999999999999"))

    @Test fun screencastTimestamps() = assertEquals(
        listOf(
            "Screencast from 2026-01-01 10-00-00 - first 22s.webm",
            "Screencast from 2026-01-01 10-00-00.webm",
            "Screencast from 2026-01-01 11-00-00.webm",
            "Screencast From 2026-02-01 10-00-00.webm",
        ),
        sort(
            "Screencast From 2026-02-01 10-00-00.webm",
            "Screencast from 2026-01-01 11-00-00.webm",
            "Screencast from 2026-01-01 10-00-00.webm",
            "Screencast from 2026-01-01 10-00-00 - first 22s.webm",
        ),
    )
}

class QueueLogicTest {
    private fun item(name: String) = QueueItem(name, name, 1, 1000)
    // Browse order is newest first; the queue must not depend on it.
    private val queue = QueueLogic.playOrder(listOf(item("E10"), item("E2"), item("e1")))

    @Test fun playOrderIsNatural() = assertEquals(listOf("e1", "E2", "E10"), queue.map { it.name })

    @Test fun nextAfter() {
        assertEquals("E2", QueueLogic.nextAfter(queue, "e1")?.id)
        assertEquals("E10", QueueLogic.nextAfter(queue, "E2")?.id)
        assertNull(QueueLogic.nextAfter(queue, "E10"))
        assertNull(QueueLogic.nextAfter(queue, "missing"))
    }

    @Test fun upNextWindow() {
        assertEquals(10_000L, QueueLogic.upNextWindowMs(60_000))
        assertEquals(3_000L, QueueLogic.upNextWindowMs(6_000))
    }

    @Test fun showUpNextOnlyInLastTenSeconds() {
        assertFalse(QueueLogic.showUpNext(true, false, false, 49_999, 60_000))
        assertTrue(QueueLogic.showUpNext(true, false, false, 50_000, 60_000))
        assertTrue(QueueLogic.showUpNext(true, false, false, 59_900, 60_000))
    }

    @Test fun showUpNextSuppressed() {
        assertFalse(QueueLogic.showUpNext(false, false, false, 55_000, 60_000)) // last video
        assertFalse(QueueLogic.showUpNext(true, true, false, 55_000, 60_000)) // cancelled
        assertFalse(QueueLogic.showUpNext(true, false, true, 60_000, 60_000)) // ended
        assertFalse(QueueLogic.showUpNext(true, false, false, 0, 0)) // unknown duration
    }

    @Test fun countdown() {
        assertEquals(10, QueueLogic.countdownSeconds(50_000, 60_000))
        assertEquals(1, QueueLogic.countdownSeconds(59_001, 60_000))
        assertEquals(0, QueueLogic.countdownSeconds(60_000, 60_000))
        assertEquals(0, QueueLogic.countdownSeconds(61_000, 60_000))
    }

    @Test fun autoAdvance() {
        assertTrue(QueueLogic.autoAdvanceOnEnd(hasNext = true, dismissed = false))
        assertFalse(QueueLogic.autoAdvanceOnEnd(hasNext = true, dismissed = true))
        assertFalse(QueueLogic.autoAdvanceOnEnd(hasNext = false, dismissed = false))
    }
}
