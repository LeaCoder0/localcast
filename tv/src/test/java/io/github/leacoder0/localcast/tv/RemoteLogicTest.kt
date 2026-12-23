package io.github.leacoder0.localcast.tv

import io.github.leacoder0.localcast.protocol.PlayRequest
import io.github.leacoder0.localcast.protocol.VideoEntry
import io.github.leacoder0.localcast.tv.data.PlayCheck
import io.github.leacoder0.localcast.tv.data.QueueItem
import io.github.leacoder0.localcast.tv.data.RemoteLogic
import io.github.leacoder0.localcast.tv.data.WatchEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteLogicTest {
    @Test fun lanHosts() {
        listOf("10.0.2.2", "192.168.1.101", "172.16.0.1", "172.31.255.255", "169.254.1.2", "127.0.0.1",
            "::1", "fe80::1", "[fe80::1%wlan0]", "fd12:3456::1").forEach { assertTrue(it, RemoteLogic.isLanHost(it)) }
        listOf("8.8.8.8", "172.32.0.1", "192.169.0.1", "1.2.3", "256.1.1.1", "evil.com", "localhost", "",
            "2001:db8::1", "10.0.0.1.evil.com", "01234.1.1.1").forEach { assertFalse(it, RemoteLogic.isLanHost(it)) }
    }

    private fun bad(body: String?, len: Long = body?.length?.toLong() ?: 0) =
        (RemoteLogic.check(body, len) as? PlayCheck.Bad)?.reason

    @Test fun validRequest() {
        val r = RemoteLogic.check("""{"host":"10.0.2.2","port":8796,"videoId":"abc","folderId":"f","extra":1}""", 60)
        assertEquals(PlayRequest("10.0.2.2", 8796, "abc", null, "f"), (r as PlayCheck.Ok).request)
    }

    @Test fun badRequests() {
        assertEquals("host must be a LAN address", bad("""{"host":"8.8.8.8","port":80,"videoId":"a"}"""))
        assertEquals("port out of range", bad("""{"host":"10.0.0.1","port":70000,"videoId":"a"}"""))
        assertEquals("port out of range", bad("""{"host":"10.0.0.1","port":0,"videoId":"a"}"""))
        assertEquals("videoId is empty", bad("""{"host":"10.0.0.1","port":80,"videoId":" "}"""))
        assertEquals("videoId has invalid characters", bad("""{"host":"10.0.0.1","port":80,"videoId":"../x"}"""))
        assertEquals("not a PlayRequest JSON object", bad("hello"))
        assertEquals("not a PlayRequest JSON object", bad("""{"host":"10.0.0.1"}"""))
        assertEquals("empty body", bad(""))
        assertEquals("body too large", bad("x", 9_000))
        assertEquals("body too large", bad("{" + " ".repeat(9_000) + "}"))
    }

    @Test fun ports() = assertEquals(listOf(8792, 8793, 8794, 8795, 8796), RemoteLogic.portCandidates())

    @Test fun serviceName() {
        assertEquals("Living room", RemoteLogic.serviceName(" Living room ", "BRAVIA"))
        assertEquals("BRAVIA", RemoteLogic.serviceName("", "BRAVIA"))
        assertEquals("Android TV", RemoteLogic.serviceName(null, null))
    }

    private val req = PlayRequest("10.0.2.2", 8796, "v2", "Phone name.mkv", "f")

    @Test fun resolvePrefersListingThenDetailThenHistory() {
        val listing = listOf(VideoEntry("v1", "A", 1, 0), VideoEntry("v2", "B.mkv", 222, 0, 5_000))
        assertEquals(QueueItem("v2", "B.mkv", 222, 5_000), RemoteLogic.resolveItem(req, listing, null, emptyList(), "s"))
        val detail = VideoEntry("v2", "D.mkv", 333, 0, 7_000)
        assertEquals(QueueItem("v2", "D.mkv", 333, 7_000), RemoteLogic.resolveItem(req, null, detail, emptyList(), "s"))
        val hist = listOf(
            WatchEntry(key = "s|v2|444", server = "s", videoId = "v2", name = "H.mkv", size = 444, durationMs = 9, updatedAt = 2),
            WatchEntry(key = "o|v2|1", server = "other", videoId = "v2", name = "X", size = 1, updatedAt = 9),
        )
        assertEquals(QueueItem("v2", "H.mkv", 444, 9), RemoteLogic.resolveItem(req, listOf(), null, hist, "s"))
        assertEquals(QueueItem("v2", "Phone name.mkv", 0, 0), RemoteLogic.resolveItem(req, null, null, emptyList(), "s"))
    }
}

class RemoteLaunchLogicTest {
    @Test fun decide() {
        assertEquals(io.github.leacoder0.localcast.tv.data.RemoteLaunch.IN_PLACE, io.github.leacoder0.localcast.tv.data.RemoteLaunchLogic.decide(true, false))
        assertEquals(io.github.leacoder0.localcast.tv.data.RemoteLaunch.IN_PLACE, io.github.leacoder0.localcast.tv.data.RemoteLaunchLogic.decide(true, true))
        assertEquals(io.github.leacoder0.localcast.tv.data.RemoteLaunch.BRING_TO_FRONT, io.github.leacoder0.localcast.tv.data.RemoteLaunchLogic.decide(false, true))
        assertEquals(io.github.leacoder0.localcast.tv.data.RemoteLaunch.LOAD_PAUSED, io.github.leacoder0.localcast.tv.data.RemoteLaunchLogic.decide(false, false))
    }

    @Test fun hint() {
        val l = io.github.leacoder0.localcast.tv.data.RemoteLaunchLogic
        assertEquals(io.github.leacoder0.localcast.tv.data.OverlayHint.HIDDEN, l.hint(canDrawOverlays = true, dismissed = false, settingsScreenMissing = false))
        assertEquals(io.github.leacoder0.localcast.tv.data.OverlayHint.HIDDEN, l.hint(canDrawOverlays = false, dismissed = true, settingsScreenMissing = true))
        assertEquals(io.github.leacoder0.localcast.tv.data.OverlayHint.BUTTON, l.hint(canDrawOverlays = false, dismissed = false, settingsScreenMissing = false))
        assertEquals(io.github.leacoder0.localcast.tv.data.OverlayHint.ADB_TEXT, l.hint(canDrawOverlays = false, dismissed = false, settingsScreenMissing = true))
    }
}
