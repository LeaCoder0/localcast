package io.github.leacoder0.localcast.tv

import io.github.leacoder0.localcast.protocol.VideoEntry
import io.github.leacoder0.localcast.tv.data.BrowseLogic
import io.github.leacoder0.localcast.tv.data.Episode
import io.github.leacoder0.localcast.tv.data.HostPort
import io.github.leacoder0.localcast.tv.data.HttpStatusException
import io.github.leacoder0.localcast.tv.data.PlayLink
import io.github.leacoder0.localcast.tv.data.SavedSource
import io.github.leacoder0.localcast.tv.data.SortMode
import io.github.leacoder0.localcast.tv.data.SourceLogic
import io.github.leacoder0.localcast.tv.data.WakeRetry
import io.github.leacoder0.localcast.tv.data.WatchEntry
import io.github.leacoder0.localcast.tv.data.WatchLogic
import io.github.leacoder0.localcast.tv.data.WatchMeta
import io.github.leacoder0.localcast.tv.data.WatchNextLogic
import io.github.leacoder0.localcast.tv.data.withWake
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class WatchLogicTest {
    private fun meta(id: String = "v1", name: String = "Show S01E01.mkv", dur: Long = 100_000) =
        WatchMeta("laptop", "10.0.2.2", 8796, id, name, 1234, dur, "f1", "Show")

    @Test fun legacyMigration() {
        val e = WatchLogic.parseLegacy("my-laptop|L2hvbWU|100000", "54071,216702", 7)!!
        assertEquals("my-laptop", e.server); assertEquals("L2hvbWU", e.videoId); assertEquals(100000L, e.size)
        assertEquals(54071L, e.positionMs); assertEquals(216702L, e.durationMs); assertNull(e.name)
        // Server names containing '|' keep everything before the id.
        assertEquals("a|b", WatchLogic.parseLegacy("a|b|id|5", "1,2", 0)!!.server)
        assertNull(WatchLogic.parseLegacy("nosize", "1,2", 0))
        assertNull(WatchLogic.parseLegacy("s|id|x", "1,2", 0))
        assertNull(WatchLogic.parseLegacy("s|id|5", "garbage", 0))
    }

    @Test fun migratedEntriesHiddenUntilPlayed() {
        val legacy = WatchLogic.parseLegacy("laptop|v1|1234", "5000,100000", 1)!!
        assertTrue(WatchLogic.continueRow(listOf(legacy)).isEmpty())
        val played = WatchLogic.record(legacy, meta(), 6_000, 100_000, 2)
        assertEquals(listOf(played), WatchLogic.continueRow(listOf(played)))
        assertEquals("Show S01E01.mkv", played.name)
    }

    @Test fun recordAndWatchedRules() {
        val e = WatchLogic.record(null, meta(), 30_000, 100_000, 1)
        assertEquals(30_000L, e.positionMs); assertFalse(e.watched)
        val done = WatchLogic.record(e, meta(), 96_000, 100_000, 2)
        assertTrue(done.watched); assertEquals(0L, done.positionMs)
        assertEquals(0L, WatchLogic.resumePosition(done) ?: 0)
    }

    @Test fun nextEpisodeQueuedOnlyIfUnwatched() {
        val next = meta("v2", "Show S01E02.mkv")
        val q = WatchLogic.queueNext(null, next, 5)!!
        assertTrue(q.upNext); assertEquals(listOf(q), WatchLogic.continueRow(listOf(q)))
        assertNull(WatchLogic.queueNext(q.copy(upNext = false, watched = true), next, 6))
        assertNull(WatchLogic.queueNext(q.copy(upNext = false, positionMs = 10), next, 6))
        // Starting it turns the suggestion into a normal in-progress entry.
        assertFalse(WatchLogic.record(q, next, 1_000, 100_000, 7).upNext)
    }

    @Test fun continueRowOrderAndDismiss() {
        val a = WatchLogic.record(null, meta("a"), 10_000, 100_000, 1)
        val b = WatchLogic.record(null, meta("b"), 10_000, 100_000, 3)
        val c = WatchLogic.finished(null, meta("c"), 5)
        assertEquals(listOf("b", "a"), WatchLogic.continueRow(listOf(a, b, c)).map { it.videoId })
        assertEquals(listOf("a"), WatchLogic.continueRow(listOf(a, b.copy(dismissed = true))).map { it.videoId })
        // Playing a dismissed video again brings it back.
        assertFalse(WatchLogic.record(b.copy(dismissed = true), meta("b"), 20_000, 100_000, 9).dismissed)
    }
}

class SourceLogicTest {
    private val hp1 = HostPort("192.168.1.100", 8790)

    @Test fun backoff() = assertEquals(listOf(5_000L, 10_000L, 20_000L, 30_000L, 30_000L), (1..5).map { SourceLogic.backoffMs(it) })

    @Test fun manualThenNamed() {
        var l = SourceLogic.upsert(emptyList(), hp1, null, 1, manual = true)
        assertEquals("192.168.1.100:8790", l.single().id)
        l = SourceLogic.upsert(l, hp1, "laptop", 2, features = listOf("search"))
        assertEquals(SavedSource("laptop", "192.168.1.100", 8790, 2, true, listOf("search")), l.single())
    }

    @Test fun sameNameNewAddressUpdatesInPlace() {
        val l0 = listOf(SavedSource("phone", "192.168.1.101", 8791, 1), SavedSource("laptop", "192.168.1.100", 8790, 1))
        val l = SourceLogic.upsert(l0, HostPort("192.168.1.7", 8791), "phone", 5)
        assertEquals(2, l.size)
        assertEquals("192.168.1.7", l.first { it.name == "phone" }.host)
        assertEquals(listOf("phone", "laptop"), l.map { it.name })
    }

    @Test fun mergesDuplicateRecords() {
        val l0 = listOf(SavedSource("", "10.0.2.2", 8796, 0, manual = true), SavedSource("test", "1.2.3.4", 8796, 1))
        val l = SourceLogic.upsert(l0, HostPort("10.0.2.2", 8796), "test", 9)
        assertEquals(1, l.size); assertTrue(l.single().manual); assertEquals("10.0.2.2", l.single().host)
    }

    @Test fun remove() = assertTrue(SourceLogic.remove(listOf(SavedSource("x", "h", 1)), "x").isEmpty())
}

@OptIn(ExperimentalCoroutinesApi::class)
class WakeRetryTest {
    @Test fun scheduleFitsBudget() {
        val s = WakeRetry.schedule()
        assertEquals(listOf(1_000L, 2_000L, 3_000L, 4_000L, 5_000L, 5_000L, 5_000L), s)
        assertTrue(s.sum() <= WakeRetry.BUDGET_MS)
    }

    @Test fun succeedsAfterWaking() = runTest {
        var calls = 0
        val states = ArrayList<Boolean>()
        val r = withWake({ states += it }, { testScheduler.currentTime }) {
            if (++calls < 4) throw IOException("refused") else "ok"
        }
        assertEquals("ok", r); assertEquals(4, calls)
        assertEquals(listOf(true, false), states)
        assertEquals(6_000L, testScheduler.currentTime) // 1 + 2 + 3 s of pauses
    }

    @Test fun givesUpAfterBudget() = runTest {
        var calls = 0
        try {
            withWake(clock = { testScheduler.currentTime }) { calls++; throw IOException("down") }
            fail()
        } catch (e: IOException) {
            assertEquals(8, calls)
            assertTrue(testScheduler.currentTime <= WakeRetry.BUDGET_MS)
        }
    }

    @Test fun httpErrorsAreNotRetried() = runTest {
        var calls = 0
        try {
            withWake(clock = { testScheduler.currentTime }) { calls++; throw HttpStatusException(404, "u") }
            fail()
        } catch (e: HttpStatusException) {
            assertEquals(1, calls)
        }
    }
}

class BrowseLogicTest {
    private fun v(name: String, mtime: Long = 0, size: Long = 0, dur: Long = 0) = VideoEntry(name, name, size, mtime, dur)

    @Test fun sorts() {
        val l = listOf(v("E10", 1, 30, 5), v("E2", 3, 10, 50), v("e1", 2, 20, 500))
        assertEquals(listOf("e1", "E2", "E10"), BrowseLogic.sort(l, SortMode.NAME).map { it.name })
        assertEquals(listOf("E2", "e1", "E10"), BrowseLogic.sort(l, SortMode.DATE).map { it.name })
        assertEquals(listOf("E10", "e1", "E2"), BrowseLogic.sort(l, SortMode.SIZE).map { it.name })
        assertEquals(listOf("e1", "E2", "E10"), BrowseLogic.sort(l, SortMode.DURATION).map { it.name })
    }

    @Test fun hideWatched() = assertEquals(listOf("b"), BrowseLogic.hideWatched(listOf(v("a"), v("b"))) { it.name == "a" }.map { it.name })

    @Test fun episodePatterns() {
        assertEquals(Episode(1, 3), BrowseLogic.parseEpisode("Show S01E03.mkv"))
        assertEquals(Episode(1, 3), BrowseLogic.parseEpisode("show.s1e3.720p.mkv"))
        assertEquals(Episode(2, 10), BrowseLogic.parseEpisode("Show - S02.E10 - Title.mp4"))
        assertEquals(Episode(null, 3), BrowseLogic.parseEpisode("Anime EP03.mkv"))
        assertEquals(Episode(null, 3), BrowseLogic.parseEpisode("Anime E03.mkv"))
        assertEquals(Episode(null, 3), BrowseLogic.parseEpisode("Documentary Episode 3.mp4"))
        assertEquals(Episode(null, 12), BrowseLogic.parseEpisode("ep-12.mkv"))
        assertNull(BrowseLogic.parseEpisode("misc.mp4"))
        assertNull(BrowseLogic.parseEpisode("Screencast from 2026-01-01 10-00-00.webm"))
        assertNull(BrowseLogic.parseEpisode("Theme 3.mp4"))
        assertNull(BrowseLogic.parseEpisode("HEVC 10-bit.mkv"))
    }

    @Test fun seasonRows() {
        val l = listOf(v("Show S01E03.mkv"), v("misc.mp4"), v("Show S02E01.mkv"), v("Show S01E01.mkv"), v("Show S01E02.mkv"))
        val g = BrowseLogic.groupSeries(l)!!
        assertEquals(listOf("Season 1", "Season 2", "Other"), g.map { it.title })
        assertEquals(listOf("Show S01E01.mkv", "Show S01E02.mkv", "Show S01E03.mkv"), g[0].videos.map { it.name })
        assertEquals(listOf("misc.mp4"), g[2].videos.map { it.name })
    }

    @Test fun episodesWithoutSeason() {
        val g = BrowseLogic.groupSeries(listOf(v("E10.mkv"), v("E2.mkv"), v("S01E01.mkv")))!!
        assertEquals(listOf("Season 1", "Episodes"), g.map { it.title })
        assertEquals(listOf("E2.mkv", "E10.mkv"), g[1].videos.map { it.name })
    }

    @Test fun notASeries() {
        assertNull(BrowseLogic.groupSeries(listOf(v("Show S01E01.mkv"), v("misc.mp4"))))
        assertNull(BrowseLogic.groupSeries(emptyList()))
    }
}

class DeepLinkTest {
    @Test fun roundTrip() {
        val l = PlayLink("Sam's laptop", "192.168.1.100", 8790, "L2hv+bWU=", "Show S01E01.mkv", 1234, 60_000, "Zm9s")
        val uri = l.toUri()
        assertTrue(uri.startsWith("localcast://play?"))
        assertEquals(l, PlayLink.parse(uri))
    }

    @Test fun rejectsOtherUris() {
        assertNull(PlayLink.parse("https://example.com/play?x=1"))
        assertNull(PlayLink.parse("localcast://play?host=h"))
        assertNull(PlayLink.parse(null))
        assertNotNull(PlayLink.parse("localcast://play?server=s&host=h&port=1&id=i"))
    }
}

class WatchNextLogicTest {
    private fun e(k: String) = WatchEntry(key = k, server = "s", videoId = k, name = k, positionMs = 1)

    @Test fun plan() {
        val p = WatchNextLogic.plan(listOf(e("a"), e("b")), mapOf("b" to 2L, "c" to 3L))
        assertEquals(listOf("a"), p.insert.map { it.key })
        assertEquals(listOf(2L to "b"), p.update.map { it.first to it.second.key })
        assertEquals(listOf("c" to 3L), p.delete)
    }
}
