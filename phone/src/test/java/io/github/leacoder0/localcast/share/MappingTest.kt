package io.github.leacoder0.localcast.share

import io.github.leacoder0.localcast.protocol.VideoEntry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class MappingTest {
    private val tree = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2F.hidden_test"
    private val treeDoc = "primary:Download/.hidden_test"
    private val other = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera"

    // ---------------------------------------------------------------- ids

    @Test fun `ids round-trip and are url-safe`() {
        val id = Ids.encode(tree, "$treeDoc/sub dir/x?.mkv")
        assertTrue(id, id.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        assertEquals(Ids.Doc(tree, "$treeDoc/sub dir/x?.mkv"), Ids.decode(id))
        assertEquals(id, Ids.encode(tree, "$treeDoc/sub dir/x?.mkv")) // stable
    }

    @Test fun `malformed ids don't decode`() {
        assertNull(Ids.decode(""))
        assertNull(Ids.decode("!!!"))
        assertNull(Ids.decode("1000000187"))
        val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
        assertNull(Ids.decode(b64.encodeToString("no-newline".toByteArray())))
        assertNull(Ids.decode(b64.encodeToString("\nx".toByteArray())))
        assertNull(Ids.decode(b64.encodeToString("t\n".toByteArray())))
        assertNull(Ids.decode(b64.encodeToString("t\na\nb".toByteArray())))
    }

    @Test fun `ids of untrusted trees are rejected`() {
        val treeDocOf = { t: String -> mapOf(tree to treeDoc, other to "primary:DCIM/Camera")[t] }
        val ok = Ids.encode(tree, "$treeDoc/x.mkv")
        assertEquals(Ids.Doc(tree, "$treeDoc/x.mkv"), Ids.resolve(ok, listOf(tree), treeDocOf))
        // tree no longer granted / removed
        assertNull(Ids.resolve(ok, listOf(other), treeDocOf))
        assertNull(Ids.resolve(ok, emptyList(), treeDocOf))
        // trusted tree, but document of another folder
        assertNull(Ids.resolve(Ids.encode(tree, "primary:DCIM/Camera/a.mp4"), listOf(tree, other), treeDocOf))
        // path traversal and sibling-prefix tricks
        assertNull(Ids.resolve(Ids.encode(tree, "$treeDoc/../../DCIM/a.mp4"), listOf(tree), treeDocOf))
        assertNull(Ids.resolve(Ids.encode(tree, "${treeDoc}_evil/a.mp4"), listOf(tree), treeDocOf))
        assertNull(Ids.resolve(Ids.encode(tree, "1234-ABCD:Download/.hidden_test/a.mkv"), listOf(tree), treeDocOf))
    }

    @Test fun `isInside rules`() {
        assertTrue(Ids.isInside("primary:Movies", "primary:Movies"))
        assertTrue(Ids.isInside("primary:Movies", "primary:Movies/a/b.mkv"))
        assertTrue(Ids.isInside("primary:", "primary:Movies/a.mkv")) // volume root (pre-API 30 picks)
        assertFalse(Ids.isInside("primary:Movies", "primary:Movies2/a.mkv"))
        assertFalse(Ids.isInside("primary:Movies", "primary:Movies/./a.mkv"))
        assertFalse(Ids.isInside("primary:Movies", "primary:Movies/.."))
        assertFalse(Ids.isInside("primary:Movies", ""))
        // opaque ids of other providers are left to the provider's own tree check
        assertTrue(Ids.isInside("downloads", "msf:42"))
        assertFalse(Ids.isInside("downloads", "raw:/storage/../x"))
    }

    // ---------------------------------------------------------------- media detection

    @Test fun `video by mime or by extension`() {
        assertTrue(Media.isVideo("a.mkv", "application/octet-stream"))
        assertTrue(Media.isVideo("A.MKV", null))
        assertTrue(Media.isVideo("clip", "video/mp4"))
        for (e in listOf("mp4", "m4v", "mkv", "mov", "webm", "avi", "3gp", "ts", "mts", "m2ts")) assertTrue(e, Media.isVideo("x.$e", null))
        assertFalse(Media.isVideo("song.mp3", "audio/mpeg"))
        assertFalse(Media.isVideo("notes.txt", "text/plain"))
        assertFalse(Media.isVideo("mkv", null))
    }

    @Test fun `mime from extension when SAF's is generic`() {
        assertEquals("video/x-matroska", Media.mimeFor("a.mkv", "application/octet-stream"))
        assertEquals("video/x-matroska", Media.mimeFor("a.mkv", null))
        assertEquals("video/x-matroska", Media.mimeFor("a.mkv", "audio/x-matroska"))
        assertEquals("video/webm", Media.mimeFor("a.webm", "video/webm"))
        assertEquals("video/mp4", Media.mimeFor("a.bin", "video/mp4"))
        assertEquals("video/mp2t", Media.mimeFor("a.M2TS", ""))
        assertEquals("application/octet-stream", Media.mimeFor("noext", null))
    }

    // ---------------------------------------------------------------- listing & sorting

    @Test fun `children skip hidden entries and non-videos, dirs sorted by name`() {
        val rows = listOf(
            DocRow("d/zeta", "zeta", Media.DIR_MIME, 0, 0),
            DocRow("d/.thumbnails", ".thumbnails", Media.DIR_MIME, 0, 0),
            DocRow("d/Alpha", "Alpha", Media.DIR_MIME, 0, 0),
            DocRow("d/beta", "beta", Media.DIR_MIME, 0, 0),
            DocRow("d/a.mkv", "a.mkv", "application/octet-stream", 10, 1),
            DocRow("d/.hidden.mp4", ".hidden.mp4", "video/mp4", 10, 1),
            DocRow("d/song.mp3", "song.mp3", "audio/mpeg", 10, 1),
            DocRow("d/b.mp4", "b.mp4", "video/mp4", 10, 2),
        )
        val kids = Mapping.children(rows + DocRow("d/p.jpg", "p.jpg", "image/jpeg", 5, 3) + DocRow("d/.p.png", ".p.png", null, 5, 3))
        assertEquals(listOf("Alpha", "beta", "zeta"), kids.dirs.map { it.name })
        assertEquals(setOf("a.mkv", "b.mp4"), kids.videos.map { it.name }.toSet())
        assertEquals(listOf("p.jpg"), kids.photos.map { it.name })
        assertEquals(3 + 2 + 1, kids.count) // photos count as children too
    }

    @Test fun `videos sort newest first, ties by name`() {
        fun v(name: String, mtime: Long) = VideoEntry(name, name, 1, mtime)
        val sorted = Mapping.sortVideos(listOf(v("b", 5), v("old", 1), v("A", 5), v("new", 9)))
        assertEquals(listOf("new", "A", "b", "old"), sorted.map { it.name })
    }

    @Test fun `video entry from row and meta`() {
        val e = Mapping.video("id1", DocRow("x", "x.mkv", null, -5, 1_700_000_000_123), Meta(-1, 720, 1280))
        assertEquals(VideoEntry("id1", "x.mkv", 0, 1_700_000_000_123, 0, 720, 1280), e)
    }

    @Test fun `orientation 90 and 270 swap width and height`() {
        assertEquals(1280 to 720, Mapping.displaySize(1280, 720, 0))
        assertEquals(720 to 1280, Mapping.displaySize(1280, 720, 90))
        assertEquals(1280 to 720, Mapping.displaySize(1280, 720, 180))
        assertEquals(720 to 1280, Mapping.displaySize(1280, 720, 270))
        assertEquals(720 to 1280, Mapping.displaySize(1280, 720, -90))
    }

    @Test fun `thumbnail seek is 10 percent capped at 30s`() {
        assertEquals(0, Mapping.thumbTimeUs(0))
        assertEquals(0, Mapping.thumbTimeUs(1000))
        assertEquals(2_000_000, Mapping.thumbTimeUs(20_000))
        assertEquals(30_000_000, Mapping.thumbTimeUs(3_600_000))
    }

    @Test fun `cache key changes with size and mtime`() {
        assertEquals("u|1|2", Mapping.cacheKey("u", 1, 2))
        assertFalse(Mapping.cacheKey("u", 1, 2) == Mapping.cacheKey("u", 1, 3))
    }

    @Test fun `bounded stream stops at limit`() {
        val data = ByteArray(100) { it.toByte() }
        val s = BoundedInputStream(ByteArrayInputStream(data, 10, 90), 25)
        assertArrayEquals(data.copyOfRange(10, 35), s.readBytes())
        assertEquals(-1, s.read())
    }
}
