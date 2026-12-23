package io.github.leacoder0.localcast.tv

import io.github.leacoder0.localcast.tv.data.HostPort
import io.github.leacoder0.localcast.tv.data.ResumePolicy
import io.github.leacoder0.localcast.tv.data.formatDuration
import io.github.leacoder0.localcast.tv.data.parseHostPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatDurationTest {
    @Test fun underAMinute() = assertEquals("0:09", formatDuration(9_854))
    @Test fun minutes() = assertEquals("14:26", formatDuration(866_643))
    @Test fun exactHour() = assertEquals("1:00:00", formatDuration(3_600_000))
    @Test fun hours() = assertEquals("2:03:04", formatDuration((2 * 3600 + 3 * 60 + 4) * 1000L + 999))
    @Test fun zeroAndNegative() {
        assertEquals("0:00", formatDuration(0))
        assertEquals("0:00", formatDuration(-5))
    }
}

class ResumePolicyTest {
    private val dur = 100_000L

    @Test fun keyFormat() = assertEquals("laptop|abc|1234", ResumePolicy.key("laptop", "abc", 1234))

    @Test fun storesPartialProgress() = assertEquals(40_000L, ResumePolicy.toStore(40_000, dur))

    @Test fun clearsAtOrAbove95Percent() {
        assertNull(ResumePolicy.toStore(95_000, dur))
        assertNull(ResumePolicy.toStore(99_999, dur))
        assertEquals(94_999L, ResumePolicy.toStore(94_999, dur))
    }

    @Test fun clearsAtZero() = assertNull(ResumePolicy.toStore(0, dur))

    @Test fun unknownDurationNeverCountsAsWatched() {
        assertFalse(ResumePolicy.isWatched(1_000_000, 0))
        assertEquals(5_000L, ResumePolicy.toStore(5_000, 0))
    }

    @Test fun startPosition() {
        assertEquals(0L, ResumePolicy.startPosition(null, dur))
        assertEquals(30_000L, ResumePolicy.startPosition(30_000, dur))
        assertEquals(0L, ResumePolicy.startPosition(96_000, dur))
    }

    @Test fun progress() {
        assertEquals(0.5f, ResumePolicy.progress(50_000, dur)!!, 1e-6f)
        assertNull(ResumePolicy.progress(null, dur))
        assertNull(ResumePolicy.progress(50_000, 0))
        assertNull(ResumePolicy.progress(97_000, dur))
        assertTrue(ResumePolicy.progress(1, dur)!! > 0f)
    }
}

class ParseHostPortTest {
    @Test fun ipDefaultPort() = assertEquals(HostPort("192.168.1.100", 8790), parseHostPort("192.168.1.100"))
    @Test fun ipWithPort() = assertEquals(HostPort("192.168.1.100", 8791), parseHostPort(" 192.168.1.100:8791 "))
    @Test fun urlForm() = assertEquals(HostPort("nas.local", 8790), parseHostPort("http://nas.local:8790/"))
    @Test fun ipv6() = assertEquals(HostPort("fe80::1", 9000), parseHostPort("[fe80::1]:9000"))
    @Test fun invalid() {
        assertNull(parseHostPort(""))
        assertNull(parseHostPort("host:notaport"))
        assertNull(parseHostPort("host:70000"))
        assertNull(parseHostPort("a/b"))
    }
    @Test fun baseUrl() {
        assertEquals("http://192.168.1.100:8790", HostPort("192.168.1.100", 8790).baseUrl)
        assertEquals("http://[fe80::1]:9000", HostPort("fe80::1", 9000).baseUrl)
    }
}
