package io.github.leacoder0.localcast.share

import io.github.leacoder0.localcast.protocol.PhotoEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V2Test {
    // ---------------------------------------------------------------- params

    @Test fun `frame width defaults to 320 and clamps to 160-640`() {
        assertEquals(320, Params.frameWidth(null))
        assertEquals(320, Params.frameWidth("abc"))
        assertEquals(160, Params.frameWidth("10"))
        assertEquals(160, Params.frameWidth("-5"))
        assertEquals(400, Params.frameWidth("400"))
        assertEquals(640, Params.frameWidth("99999999999999"))
    }

    @Test fun `frame time and cache bucket`() {
        assertEquals(0, Params.frameTime(null))
        assertEquals(0, Params.frameTime("-100"))
        assertEquals(12345, Params.frameTime("12345"))
        assertEquals(0, Params.frameBucket(4999))
        assertEquals(5000, Params.frameBucket(5000))
        assertEquals(10000, Params.frameBucket(14999))
    }

    @Test fun `image width defaults to 1920, max 3840`() {
        assertEquals(1920, Params.imageWidth(null))
        assertEquals(3840, Params.imageWidth("8000"))
        assertEquals(800, Params.imageWidth("800"))
        assertEquals(Params.IMAGE_W_MIN, Params.imageWidth("0"))
    }

    @Test fun `limits default and clamp to 1-200`() {
        assertEquals(50, Params.limit(null, Params.SEARCH_LIMIT_DEFAULT))
        assertEquals(40, Params.limit("", Params.RECENT_LIMIT_DEFAULT))
        assertEquals(200, Params.limit("1000", 50))
        assertEquals(1, Params.limit("0", 50))
        assertEquals(7, Params.limit("7", 50))
    }

    // ---------------------------------------------------------------- photos

    @Test fun `photo by mime or extension, never a video`() {
        for (e in listOf("jpg", "JPEG", "png", "webp", "heic", "heif", "gif")) assertTrue(e, Media.isPhoto("x.$e", null))
        assertTrue(Media.isPhoto("noext", "image/avif"))
        assertTrue(Media.isPhoto("x.jpg", "application/octet-stream"))
        assertFalse(Media.isPhoto("x.mp4", null))
        assertFalse(Media.isPhoto("x.mkv", "image/x-weird"))
        assertFalse(Media.isPhoto("x.txt", "text/plain"))
    }

    @Test fun `photos sort newest first`() {
        val s = Mapping.sortPhotos(listOf(PhotoEntry("a", "a", 1, 1), PhotoEntry("b", "b", 1, 9), PhotoEntry("C", "C", 1, 9)))
        assertEquals(listOf("b", "C", "a"), s.map { it.id })
    }

    @Test fun `image sizing`() {
        assertEquals(1920 to 1440, Imaging.fitWidth(4000, 3000, 1920))
        assertEquals(1920 to 2560, Imaging.fitWidth(3000, 4000, 1920))
        assertEquals(800 to 600, Imaging.fitWidth(800, 600, 1920)) // never upscaled
        assertEquals(1, Imaging.sampleSize(1000, 1920))
        assertEquals(2, Imaging.sampleSize(4000, 1920))
        assertEquals(8, Imaging.sampleSize(4000, 480))
    }

    @Test fun `exif orientation mapping`() {
        assertEquals(0 to false, Imaging.exif(1))
        assertEquals(0 to false, Imaging.exif(0))
        assertEquals(90 to false, Imaging.exif(6))
        assertEquals(180 to false, Imaging.exif(3))
        assertEquals(270 to false, Imaging.exif(8))
        assertEquals(0 to true, Imaging.exif(2))
        assertEquals(90 to true, Imaging.exif(5))
    }

    // ---------------------------------------------------------------- index queries

    private val t1 = "tree1"
    private val t2 = "tree2"
    private fun e(name: String, mtime: Long, tree: String = t1, path: String = "Movies") =
        IndexEntry("id-$name", tree, DocRow("doc/$name", name, "video/mp4", 1, mtime), "f-$path", path)

    private val entries = listOf(
        e("Holiday.mp4", 10), e("holiday-2.mkv", 30, path = "Movies/sub"), e("other.mp4", 50),
        e("x.mkv", 40, tree = t2, path = ".hidden_test"), e("HOLIDAY_old.mov", 5, tree = t2),
    )

    @Test fun `search is a case-insensitive substring match, newest first`() {
        val r = IndexQuery.search(entries, "holiday", 50, setOf(t1, t2))
        assertEquals(listOf("holiday-2.mkv", "Holiday.mp4", "HOLIDAY_old.mov"), r.map { it.row.name })
        assertEquals("Movies/sub", r[0].folderPath)
        assertEquals(listOf("x.mkv"), IndexQuery.search(entries, ".MKV", 50, setOf(t2)).map { it.row.name })
        assertTrue(IndexQuery.search(entries, "nothing-like-this", 50, setOf(t1, t2)).isEmpty())
        assertTrue(IndexQuery.search(entries, "  ", 50, setOf(t1, t2)).isEmpty())
    }

    @Test fun `search honours limit and drops untrusted trees`() {
        assertEquals(1, IndexQuery.search(entries, "holiday", 1, setOf(t1, t2)).size)
        assertEquals(listOf("holiday-2.mkv", "Holiday.mp4"), IndexQuery.search(entries, "holiday", 50, setOf(t1)).map { it.row.name })
    }

    @Test fun `recent is newest first across trees`() {
        assertEquals(
            listOf("other.mp4", "x.mkv", "holiday-2.mkv", "Holiday.mp4", "HOLIDAY_old.mov"),
            IndexQuery.recent(entries, 10, setOf(t1, t2)).map { it.row.name },
        )
        assertEquals(listOf("other.mp4", "x.mkv"), IndexQuery.recent(entries, 2, setOf(t1, t2)).map { it.row.name })
        assertEquals(listOf("x.mkv", "HOLIDAY_old.mov"), IndexQuery.recent(entries, 10, setOf(t2)).map { it.row.name })
    }
}
