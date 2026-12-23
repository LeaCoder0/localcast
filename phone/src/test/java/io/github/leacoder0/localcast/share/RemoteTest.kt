package io.github.leacoder0.localcast.share

import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import io.github.leacoder0.localcast.protocol.PlayRequest
import io.github.leacoder0.localcast.protocol.VideoEntry
import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList

class RemoteTest {
    private val video = VideoEntry("vid-1", "beach holiday.mp4", 10, 20, durationMs = 65_000)

    // ---------------------------------------------------------------- request

    @Test fun `request carries the phone's host, port and the server's ids`() {
        val r = Remote.request("192.168.1.42", 8791, video, "folder-9")
        assertEquals(PlayRequest("192.168.1.42", 8791, "vid-1", "beach holiday.mp4", "folder-9"), r)
        assertEquals(
            """{"host":"192.168.1.42","port":8791,"videoId":"vid-1","name":"beach holiday.mp4","folderId":"folder-9"}""",
            Remote.requestJson(r),
        )
        // Root-level pick (no folder): folderId is omitted, not null.
        assertEquals(
            """{"host":"10.0.0.2","port":8791,"videoId":"vid-1","name":"beach holiday.mp4"}""",
            Remote.requestJson(Remote.request("10.0.0.2", 8791, video, null)),
        )
    }

    // ---------------------------------------------------------------- choosing a TV

    private val living = Tv("svc-living", "Living room", "192.168.1.9", 8792)
    private val bed = Tv("svc-bed", "Bedroom", "192.168.1.10", 8792)

    @Test fun `no TVs, one TV confirms, several TVs pick with last used preselected`() {
        assertEquals(TvChoice.None, Remote.choice(emptyList(), null))
        assertEquals(TvChoice.Confirm(living), Remote.choice(listOf(living), "svc-bed"))
        assertEquals(TvChoice.Pick(listOf(bed, living), bed), Remote.choice(listOf(living, bed), null)) // by name
        assertEquals(TvChoice.Pick(listOf(living, bed), living), Remote.choice(listOf(bed, living), "svc-living"))
        assertEquals(TvChoice.Pick(listOf(bed, living), bed), Remote.choice(listOf(living, bed), "gone-tv"))
    }

    // ---------------------------------------------------------------- errors

    @Test fun `outcomes map to readable messages`() {
        assertNull(Remote.errorMessage(PlayOutcome.Http(202, ""), "TV"))
        assertEquals("TV rejected the request: missing videoId",
            Remote.errorMessage(PlayOutcome.Http(400, """{"error":"missing videoId"}"""), "TV"))
        assertEquals("TV rejected the request: bad json", Remote.errorMessage(PlayOutcome.Http(400, "bad json"), "TV"))
        assertEquals("TV rejected the request", Remote.errorMessage(PlayOutcome.Http(400, ""), "TV"))
        assertTrue(Remote.errorMessage(PlayOutcome.Http(404, ""), "TV")!!.contains("update the TV app"))
        assertEquals("TV had an internal error (500)", Remote.errorMessage(PlayOutcome.Http(500, ""), "TV"))
        assertTrue(Remote.errorMessage(PlayOutcome.Failed(SocketTimeoutException()), "TV")!!.contains("didn't answer"))
        assertTrue(Remote.errorMessage(PlayOutcome.Failed(ConnectException("refused")), "TV")!!.contains("TV app running"))
        assertTrue(Remote.errorMessage(PlayOutcome.Failed(NoRouteToHostException()), "TV")!!.contains("same Wi-Fi"))
        assertEquals("Couldn't reach TV: boom", Remote.errorMessage(PlayOutcome.Failed(IllegalStateException("boom")), "TV"))
    }

    // ---------------------------------------------------------------- small helpers

    @Test fun `manual addresses`() {
        assertEquals("192.168.1.9" to 8792, Remote.parseAddress("192.168.1.9"))
        assertEquals("192.168.1.9" to 9000, Remote.parseAddress(" http://192.168.1.9:9000/ "))
        assertEquals("tv.local" to 8792, Remote.parseAddress("tv.local"))
        assertEquals("fe80::1" to 8792, Remote.parseAddress("[fe80::1]"))
        assertEquals("fe80::1" to 99, Remote.parseAddress("[fe80::1]:99"))
        assertNull(Remote.parseAddress(""))
        assertNull(Remote.parseAddress("host:notaport"))
        assertNull(Remote.parseAddress("host:70000"))
        assertNull(Remote.parseAddress("a b"))
    }

    @Test fun durations() {
        assertEquals("", Remote.duration(0))
        assertEquals("0:05", Remote.duration(5_400))
        assertEquals("1:05", Remote.duration(65_000))
        assertEquals("1:01:01", Remote.duration(3_661_000))
    }

    // ---------------------------------------------------------------- TvClient against a fake TV

    private class FakeTv(private val playStatus: NanoHTTPD.Response.Status) : NanoHTTPD("127.0.0.1", 0) {
        val bodies = CopyOnWriteArrayList<String>()
        val contentTypes = CopyOnWriteArrayList<String>()

        override fun serve(session: IHTTPSession): Response = when {
            session.method == Method.GET && session.uri == LocalcastProtocol.PATH_INFO ->
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"name":"Fake BRAVIA","platform":"androidtv","protocol":2}""")
            session.method == Method.POST && session.uri == LocalcastProtocol.PATH_TV_PLAY -> {
                val files = HashMap<String, String>()
                session.parseBody(files)
                bodies += files["postData"].orEmpty()
                contentTypes += session.headers["content-type"].orEmpty()
                if (playStatus == Response.Status.BAD_REQUEST) newFixedLengthResponse(playStatus, "application/json", """{"error":"bad videoId"}""")
                else newFixedLengthResponse(playStatus, "application/json", "")
            }
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
        }
    }

    private fun <T> withTv(status: NanoHTTPD.Response.Status, block: (FakeTv, Tv) -> T): T {
        val fake = FakeTv(status).apply { start(5000, true) }
        try {
            return block(fake, Tv("k", "Fake", "127.0.0.1", fake.listeningPort))
        } finally {
            fake.stop()
        }
    }

    @Test fun `client reads the TV name and posts the exact JSON`() = withTv(NanoHTTPD.Response.Status.ACCEPTED) { fake, tv ->
        assertEquals("Fake BRAVIA", TvClient().info(tv.host, tv.port)?.name)
        val req = Remote.request("10.0.2.16", 8791, video, "folder-9")
        val outcome = TvClient().play(tv, req)
        assertEquals(PlayOutcome.Http(202, ""), outcome)
        assertNull(Remote.errorMessage(outcome, tv.name))
        assertEquals(listOf(Remote.requestJson(req)), fake.bodies)
        assertEquals(req, LocalcastProtocol.json.decodeFromString(PlayRequest.serializer(), fake.bodies.single()))
        assertTrue(fake.contentTypes.single().startsWith("application/json"))
    }

    @Test fun `client surfaces 400 bodies`() = withTv(NanoHTTPD.Response.Status.BAD_REQUEST) { _, tv ->
        val outcome = TvClient().play(tv, Remote.request("10.0.2.16", 8791, video, null))
        assertEquals("Fake rejected the request: bad videoId", Remote.errorMessage(outcome, tv.name))
    }

    @Test fun `client maps a dead TV to a readable error`() {
        val port = ServerSocket(0).use { it.localPort } // free port, nothing listening
        val tv = Tv("k", "Gone", "127.0.0.1", port)
        assertNull(TvClient().info(tv.host, tv.port))
        val msg = Remote.errorMessage(TvClient(1000, 1000).play(tv, Remote.request("h", 1, video, null)), tv.name)
        assertEquals("Couldn't connect to Gone; is the TV app running?", msg)
    }
}
