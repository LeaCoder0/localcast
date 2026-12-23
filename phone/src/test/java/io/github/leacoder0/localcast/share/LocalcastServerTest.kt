package io.github.leacoder0.localcast.share

import io.github.leacoder0.localcast.protocol.BrowseResponse
import io.github.leacoder0.localcast.protocol.DirEntry
import io.github.leacoder0.localcast.protocol.Features
import io.github.leacoder0.localcast.protocol.VideoListResponse
import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import io.github.leacoder0.localcast.protocol.ServerInfo
import io.github.leacoder0.localcast.protocol.SubtitleEntry
import io.github.leacoder0.localcast.protocol.SubtitleListResponse
import io.github.leacoder0.localcast.protocol.VideoEntry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

class LocalcastServerTest {
    private val content = ByteArray(1000) { (it * 7).toByte() }
    private val openFiles = AtomicInteger()

    private val library = object : VideoLibrary {
        override fun roots() = listOf(DirEntry("-5", "Camera", 1))
        override fun browse(dirId: String) =
            if (dirId == "-5") BrowseResponse(videos = listOf(VideoEntry("7", "a.mp4", content.size.toLong(), 1, 2, 3, 4))) else null

        override fun media(id: String): MediaFile? {
            if (id == "666") throw IllegalStateException("boom")
            if (id != "7") return null
            openFiles.incrementAndGet()
            return FakeFile()
        }

        inner class FakeFile : MediaFile {
            override val size = content.size.toLong()
            override val mime = "video/mp4"
            override fun open(start: Long, length: Long): InputStream {
                val file = this
                return object : FilterInputStream(ByteArrayInputStream(content, start.toInt(), length.toInt())) {
                    override fun close() { super.close(); file.close() }
                }
            }
            private val closed = java.util.concurrent.atomic.AtomicBoolean()

            /** Idempotent like ParcelFileDescriptor.close(): NanoHTTPD closes the body stream twice. */
            override fun close() { if (closed.compareAndSet(false, true)) openFiles.decrementAndGet() }
        }

        override fun thumbnail(id: String) = if (id == "7") byteArrayOf(-1, -40, -1, -39) else null

        override val features = listOf(Features.FRAMES, Features.SEARCH, Features.RECENT, Features.PHOTOS, Features.SUBTITLES)
        override fun frame(id: String, tMs: Long, width: Int) =
            if (id == "7") "frame:$tMs:$width".toByteArray() else null

        override fun search(query: String, limit: Int) =
            listOf(VideoEntry("7", "a.mp4", 1, 1, folderId = "-5", folderPath = "Camera/$query"), VideoEntry("8", "b.mp4", 1, 0))
                .take(limit)

        override fun recent(limit: Int) = List(limit) { VideoEntry("$it", "v$it.mp4", 1, 100L - it) }
        override fun image(id: String, width: Int) = if (id == "p1") "image:$width".toByteArray() else null
        override fun subtitles(videoId: String) = if (videoId == "7") listOf(SubtitleEntry("s1", "a.srt", "srt")) else null
        override fun subtitle(id: String) = if (id == "s1") "1\n00:00:01,000 --> 00:00:02,000\nhéllo\n" to "srt" else null
    }

    private lateinit var server: LocalcastServer
    private lateinit var base: String

    @Before fun start() {
        server = LocalcastServer(0, library, { "Pixel Test" }, "127.0.0.1")
        server.start(5000, true)
        base = "http://127.0.0.1:${server.listeningPort}"
    }

    @After fun stop() = server.stop()

    private class Res(val code: Int, val headers: Map<String, String>, val body: ByteArray)

    private fun req(path: String, range: String? = null, method: String = "GET"): Res {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        range?.let { c.setRequestProperty("Range", it) }
        val code = c.responseCode
        val stream = if (code >= 400) c.errorStream else c.inputStream
        val body = stream?.use { it.readBytes() } ?: ByteArray(0)
        val headers = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.last() }
        return Res(code, headers, body)
    }

    private fun json(r: Res) = r.body.toString(Charsets.UTF_8)

    @Test fun info() {
        val r = req("/api/info")
        assertEquals(200, r.code)
        assertEquals("application/json", r.headers["content-type"])
        val info = LocalcastProtocol.json.decodeFromString(ServerInfo.serializer(), json(r))
        assertEquals(ServerInfo("Pixel Test", "android", 2, listOf("frames", "search", "recent", "photos", "subtitles")), info)
        assertFalse(info.has(Features.CHAPTERS))
        assertFalse(info.has(Features.TRANSCODE))
    }

    @Test fun browse() {
        val root = LocalcastProtocol.json.decodeFromString(BrowseResponse.serializer(), json(req("/api/browse")))
        assertEquals(listOf(DirEntry("-5", "Camera", 1)), root.dirs)
        assertTrue(root.videos.isEmpty())
        val dir = LocalcastProtocol.json.decodeFromString(BrowseResponse.serializer(), json(req("/api/browse?dir=-5")))
        assertEquals(listOf("7"), dir.videos.map { it.id })
        val missing = req("/api/browse?dir=nope")
        assertEquals(404, missing.code)
        assertEquals("""{"error":"no such dir"}""", json(missing))
    }

    @Test fun `full media`() {
        val r = req("/media/7")
        assertEquals(200, r.code)
        assertEquals("video/mp4", r.headers["content-type"])
        assertEquals("bytes", r.headers["accept-ranges"])
        assertEquals("1000", r.headers["content-length"])
        assertNull(r.headers["content-range"])
        assertArrayEquals(content, r.body)
        Thread.sleep(100)
        assertEquals(0, openFiles.get())
    }

    @Test fun `partial media`() {
        val r = req("/media/7", "bytes=100-199")
        assertEquals(206, r.code)
        assertEquals("bytes 100-199/1000", r.headers["content-range"])
        assertEquals("100", r.headers["content-length"])
        assertArrayEquals(content.copyOfRange(100, 200), r.body)
        val tail = req("/media/7", "bytes=-10")
        assertEquals("bytes 990-999/1000", tail.headers["content-range"])
        assertArrayEquals(content.copyOfRange(990, 1000), tail.body)
        val open = req("/media/7", "bytes=995-")
        assertArrayEquals(content.copyOfRange(995, 1000), open.body)
    }

    @Test fun `unsatisfiable range is 416`() {
        val r = req("/media/7", "bytes=999999999-")
        assertEquals(416, r.code)
        assertEquals("bytes */1000", r.headers["content-range"])
        assertEquals(0, r.body.size)
        assertEquals(0, openFiles.get())
    }

    @Test fun `unknown or bad ids are 404`() {
        for (p in listOf("/media/8", "/media/abc", "/media/", "/media/-7", "/thumb/8", "/thumb/x", "/nope")) {
            assertEquals(p, 404, req(p).code)
        }
    }

    @Test fun `handler exceptions become 500`() {
        val r = req("/media/666")
        assertEquals(500, r.code)
        assertTrue(json(r).contains("internal error"))
        assertEquals(200, req("/api/info").code)
    }

    @Test fun thumb() {
        val r = req("/thumb/7")
        assertEquals(200, r.code)
        assertEquals("image/jpeg", r.headers["content-type"])
        assertArrayEquals(byteArrayOf(-1, -40, -1, -39), r.body)
    }

    /** Raw socket: HEAD must advertise the length but send no body, so keep-alive stays in sync. */
    @Test fun `head sends headers only`() {
        Socket("127.0.0.1", server.listeningPort).use { s ->
            s.soTimeout = 3000
            val out = s.getOutputStream()
            out.write("HEAD /media/7 HTTP/1.1\r\nHost: x\r\nRange: bytes=0-99\r\n\r\nGET /api/info HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val all = s.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
            val parts = all.split("\r\n\r\n", limit = 2)
            val head = parts[0]
            assertTrue(head, head.startsWith("HTTP/1.1 206"))
            assertTrue(head, head.contains("Content-Length: 100"))
            assertTrue(head, head.contains("Content-Range: bytes 0-99/1000"))
            // Next bytes on the wire must be the second response, not media bytes.
            assertTrue(parts[1], parts[1].startsWith("HTTP/1.1 200"))
            assertTrue(parts[1], parts[1].endsWith("""{"name":"Pixel Test","platform":"android","protocol":2,"features":["frames","search","recent","photos","subtitles"]}"""))
        }
        Thread.sleep(100)
        assertEquals(0, openFiles.get())
    }

    // ---------------------------------------------------------------- v2 routes

    private fun list(r: Res) = LocalcastProtocol.json.decodeFromString(VideoListResponse.serializer(), json(r)).videos

    @Test fun `search needs q, passes the clamped limit and returns folders`() {
        assertEquals(400, req("/api/search").code)
        assertEquals(400, req("/api/search?q=%20%20").code)
        val r = req("/api/search?q=hol")
        assertEquals(200, r.code)
        val v = list(r)
        assertEquals(listOf("7", "8"), v.map { it.id })
        assertEquals("-5", v[0].folderId)
        assertEquals("Camera/hol", v[0].folderPath)
        assertEquals(1, list(req("/api/search?q=hol&limit=1")).size)
    }

    @Test fun `recent defaults to 40 and caps at 200`() {
        assertEquals(40, list(req("/api/recent")).size)
        assertEquals(200, list(req("/api/recent?limit=5000")).size)
        assertEquals(listOf("0", "1", "2"), list(req("/api/recent?limit=3")).map { it.id })
    }

    @Test fun `frame parameters are parsed and clamped`() {
        assertEquals("frame:0:320", String(req("/frame/7").body))
        assertEquals("frame:5000:640", String(req("/frame/7?t=5000&w=9999").body))
        assertEquals("frame:0:160", String(req("/frame/7?t=-3&w=1").body))
        assertEquals("image/jpeg", req("/frame/7").headers["content-type"])
    }

    @Test fun `image width defaults and clamps`() {
        assertEquals("image:1920", String(req("/image/p1").body))
        assertEquals("image:3840", String(req("/image/p1?w=10000").body))
        assertEquals("image:800", String(req("/image/p1?w=800").body))
    }

    @Test fun `unknown ids 404 on every v2 endpoint`() {
        for (p in listOf("/frame/nope", "/frame/", "/image/nope", "/image/", "/api/video/nope", "/api/video/")) {
            assertEquals(p, 404, req(p).code)
        }
    }

    @Test fun subtitles() {
        val list = LocalcastProtocol.json.decodeFromString(SubtitleListResponse.serializer(), json(req("/api/subs/7")))
        assertEquals(listOf(SubtitleEntry("s1", "a.srt", "srt", matched = true)), list.subs)
        val r = req("/sub/s1")
        assertEquals(200, r.code)
        assertEquals("application/x-subrip; charset=utf-8", r.headers["content-type"])
        assertTrue(json(r).contains("héllo"))
        assertEquals(404, req("/api/subs/nope").code)
        assertEquals(404, req("/sub/nope").code)
    }

    @Test fun `unadvertised features are not routed`() {
        server.stop()
        val v1 = object : VideoLibrary by library {
            override val features: List<String> = emptyList()
        }
        server = LocalcastServer(0, v1, { "v1" }, "127.0.0.1").apply { start(5000, true) }
        base = "http://127.0.0.1:${server.listeningPort}"
        for (p in listOf("/api/search?q=a", "/api/recent", "/frame/7", "/image/p1", "/api/subs/7", "/sub/s1")) assertEquals(p, 404, req(p).code)
        assertEquals(emptyList<String>(), LocalcastProtocol.json.decodeFromString(ServerInfo.serializer(), json(req("/api/info"))).features)
    }
}
