package io.github.leacoder0.localcast.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class ByteRangeTest {
    @Test fun noHeader() {
        assertNull(ByteRange.parse(null, 100))
        assertNull(ByteRange.parse("", 100))
    }

    @Test fun forms() {
        assertEquals(ByteRange(0, 99), ByteRange.parse("bytes=0-99", 1000))
        assertEquals(ByteRange(500, 999), ByteRange.parse("bytes=500-", 1000))
        assertEquals(ByteRange(900, 999), ByteRange.parse("bytes=-100", 1000))
        assertEquals(ByteRange(0, 999), ByteRange.parse("bytes=-5000", 1000))
        assertEquals(ByteRange(900, 999), ByteRange.parse("bytes=900-5000", 1000))
        assertEquals("bytes 0-99/1000", ByteRange(0, 99).contentRange(1000))
        assertEquals(100, ByteRange(0, 99).length)
    }

    @Test fun invalid() {
        for (h in listOf("bytes=1000-", "bytes=5-2", "bytes=-", "bytes=-0", "items=0-1", "bytes=0-1,5-6")) {
            try {
                ByteRange.parse(h, 1000); fail("expected 416 for $h")
            } catch (_: ByteRange.Unsatisfiable) {
            }
        }
    }
}

class JsonTest {
    /** Exact shape the laptop server returns; unknown keys must be ignored. */
    @Test fun decodesLaptopBrowse() {
        val raw = """{"dirs":[{"id":"L2E","name":"Videos","count":2}],
            "videos":[{"id":"x","name":"a.webm","size":100000,"mtime":1767225600000,
            "durationMs":18481,"width":1280,"height":720,"extra":true}]}"""
        val r = LocalcastProtocol.json.decodeFromString(BrowseResponse.serializer(), raw)
        assertEquals("Videos", r.dirs.single().name)
        assertEquals(18481L, r.videos.single().durationMs)
    }

    /** A v1 server's /api/info (no features) must decode with nothing enabled. */
    @Test fun v1InfoHasNoFeatures() {
        val info = LocalcastProtocol.json.decodeFromString(ServerInfo.serializer(), """{"name":"old","platform":"linux","protocol":1}""")
        assertEquals(emptyList<String>(), info.features)
        assertEquals(false, info.has(Features.SEARCH))
    }

    @Test fun v2ShapesRoundTrip() {
        val j = LocalcastProtocol.json
        val info = ServerInfo("lap", "linux", features = listOf(Features.SEARCH, Features.CHAPTERS))
        assertEquals(true, j.decodeFromString(ServerInfo.serializer(), j.encodeToString(ServerInfo.serializer(), info)).has(Features.CHAPTERS))
        val v = VideoEntry("x", "a.mkv", 1, 2, chapters = listOf(Chapter("Intro", 0, 90_000)), folderId = "d", folderPath = "Videos/A")
        assertEquals(v, j.decodeFromString(VideoEntry.serializer(), j.encodeToString(VideoEntry.serializer(), v)))
        // browse-style entries must not carry null keys on the wire
        val plain = j.encodeToString(VideoEntry.serializer(), VideoEntry("x", "a.mkv", 1, 2))
        assertEquals(false, plain.contains("chapters") || plain.contains("folderId"))
        val r = j.decodeFromString(BrowseResponse.serializer(), """{"dirs":[],"videos":[],"photos":[{"id":"p","name":"a.jpg","size":3,"mtime":4}]}""")
        assertEquals("a.jpg", r.photos.single().name)
        assertEquals("http://h:1/hls/abc/index.m3u8", LocalcastProtocol.hlsUrl("http://h:1", "abc"))
    }
}
