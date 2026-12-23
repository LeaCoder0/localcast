package io.github.leacoder0.localcast.share

import io.github.leacoder0.localcast.protocol.BrowseResponse
import io.github.leacoder0.localcast.protocol.DirEntry
import io.github.leacoder0.localcast.protocol.PhotoEntry
import io.github.leacoder0.localcast.protocol.SubtitleEntry
import io.github.leacoder0.localcast.protocol.VideoEntry
import java.io.Closeable
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Base64

/** What the HTTP server serves. The Android implementation is [SafLibrary]; tests use a fake. */
interface VideoLibrary {
    /** One entry per shared root folder. */
    fun roots(): List<DirEntry>

    /** Sub-dirs (by name) and videos (newest first) of [dirId]; null if it doesn't exist or isn't shared. */
    fun browse(dirId: String): BrowseResponse?

    /** An opened video, or null if [id] doesn't exist / isn't shared / isn't a video. */
    fun media(id: String): MediaFile?

    /** JPEG bytes (video or photo), or null if [id] doesn't exist / can't be thumbnailed. */
    fun thumbnail(id: String): ByteArray?

    // ---------------------------------------------------------------- v2 (optional)

    /** v2 features actually implemented; the server only routes these. */
    val features: List<String> get() = emptyList()

    /** JPEG frame near [tMs], [width] px wide ([Features.FRAMES]). */
    fun frame(id: String, tMs: Long, width: Int): ByteArray? = null

    /** Videos whose name contains [query] (case-insensitive), with folder filled in ([Features.SEARCH]). */
    fun search(query: String, limit: Int): List<VideoEntry> = emptyList()

    /** Newest videos across all folders, with folder filled in ([Features.RECENT]). */
    fun recent(limit: Int): List<VideoEntry> = emptyList()

    /** JPEG of a photo, at most [width] px wide ([Features.PHOTOS]). */
    fun image(id: String, width: Int): ByteArray? = null

    /** One video with folder filled in (no chapters); unadvertised. */
    fun video(id: String): VideoEntry? = null

    /** Sidecar subtitle files for a video, or null if [videoId] isn't a shared video ([Features.SUBTITLES]). */
    fun subtitles(videoId: String): List<SubtitleEntry>? = null

    /** A subtitle file as UTF-8 text plus its format ("srt", …), or null ([Features.SUBTITLES]). */
    fun subtitle(id: String): Pair<String, String>? = null
}

interface MediaFile : Closeable {
    val size: Long
    val mime: String

    /** Bytes `[start, start + length)`. Ownership moves to the stream: closing it releases this file. */
    fun open(start: Long, length: Long): InputStream
}

// ---------------------------------------------------------------- pure logic (unit-tested)

/** Opaque, URL-safe, restart-stable ids: base64url(`treeUri \n documentId`). */
object Ids {
    private val enc = Base64.getUrlEncoder().withoutPadding()
    private val dec = Base64.getUrlDecoder()

    data class Doc(val treeUri: String, val docId: String)

    fun encode(treeUri: String, docId: String): String = enc.encodeToString("$treeUri\n$docId".toByteArray())

    fun decode(id: String): Doc? {
        if (id.isEmpty() || id.length > MAX_ID_LEN) return null
        val raw = try {
            String(dec.decode(id), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val nl = raw.indexOf('\n')
        if (nl <= 0 || nl == raw.length - 1 || raw.indexOf('\n', nl + 1) >= 0) return null
        return Doc(raw.substring(0, nl), raw.substring(nl + 1))
    }

    /**
     * Decode [id] and accept it only if its tree is one of [trustedTrees] and its document lies inside that tree.
     * Returns null (→ 404) otherwise.
     */
    fun resolve(id: String, trustedTrees: Collection<String>, treeDocId: (String) -> String?): Doc? {
        val doc = decode(id) ?: return null
        if (doc.treeUri !in trustedTrees) return null
        val root = treeDocId(doc.treeUri) ?: return null
        return doc.takeIf { isInside(root, it.docId) }
    }

    /**
     * Defence in depth on top of the provider's own tree check (`buildDocumentUriUsingTree` + `enforceTree`):
     * no `.`/`..` path segments ever, and for path-style ids (`primary:DCIM/Camera`, ExternalStorageProvider)
     * the document must be the tree root or below it. Opaque ids of other providers are left to the provider.
     */
    fun isInside(treeDocId: String, docId: String): Boolean {
        if (docId == treeDocId) return true
        if (docId.isEmpty() || docId.split('/', ':').any { it == "." || it == ".." }) return false
        val colon = treeDocId.indexOf(':')
        if (colon < 0) return true
        val volume = treeDocId.substring(0, colon + 1)
        if (!docId.startsWith(volume)) return false
        val base = treeDocId.trimEnd('/')
        return base == volume || docId.startsWith("$base/")
    }

    private const val MAX_ID_LEN = 4096
}

/** Video detection and mime mapping, mirroring the laptop server (`localcast.py`). */
object Media {
    val VIDEO_EXTS = setOf("mp4", "m4v", "mkv", "mov", "webm", "avi", "3gp", "ts", "mts", "m2ts")
    private val MIME_BY_EXT = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mkv" to "video/x-matroska", "webm" to "video/webm",
        "mov" to "video/quicktime", "avi" to "video/x-msvideo", "3gp" to "video/3gpp",
        "ts" to "video/mp2t", "mts" to "video/mp2t", "m2ts" to "video/mp2t",
    )
    const val DIR_MIME = "vnd.android.document/directory"
    const val GENERIC_MIME = "application/octet-stream"

    val PHOTO_EXTS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif")

    fun ext(name: String): String = name.substringAfterLast('.', "").lowercase()
    fun isHidden(name: String) = name.startsWith(".")
    fun isVideo(name: String, mime: String?) = mime?.startsWith("video/") == true || ext(name) in VIDEO_EXTS

    /** A photo by mime or extension; a video never also counts as a photo. */
    fun isPhoto(name: String, mime: String?) =
        !isVideo(name, mime) && (mime?.startsWith("image/") == true || ext(name) in PHOTO_EXTS)

    /** SAF's mime when it is a real video type, else the extension's (SAF may say octet-stream for mkv). */
    fun mimeFor(name: String, mime: String?): String =
        mime?.takeIf { it.startsWith("video/") } ?: MIME_BY_EXT[ext(name)] ?: mime ?: GENERIC_MIME
}

/** A row of `buildChildDocumentsUriUsingTree`. LAST_MODIFIED is epoch millis. */
data class DocRow(val docId: String, val name: String, val mime: String?, val size: Long, val lastModified: Long) {
    val isDir get() = mime == Media.DIR_MIME
}

/** Video metadata from MediaMetadataRetriever (display size, i.e. rotation already applied). */
@kotlinx.serialization.Serializable
data class Meta(val durationMs: Long = 0, val width: Int = 0, val height: Int = 0)

data class Children(val dirs: List<DocRow>, val videos: List<DocRow>, val photos: List<DocRow>) {
    /** Direct children as counted in [DirEntry.count]. */
    val count get() = dirs.size + videos.size + photos.size
}

object Mapping {
    /** Visible children split into dirs (by name), videos and photos; dot-named entries and other files are dropped. */
    fun children(rows: List<DocRow>): Children {
        val visible = rows.filter { it.name.isNotEmpty() && !Media.isHidden(it.name) }
        val dirs = visible.filter { it.isDir }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, DocRow::name))
        val files = visible.filter { !it.isDir }
        return Children(dirs, files.filter { Media.isVideo(it.name, it.mime) }, files.filter { Media.isPhoto(it.name, it.mime) })
    }

    fun photo(id: String, row: DocRow) =
        PhotoEntry(id = id, name = row.name, size = maxOf(0, row.size), mtime = maxOf(0, row.lastModified))

    /** Photos newest first, ties by name. */
    fun sortPhotos(photos: List<PhotoEntry>): List<PhotoEntry> =
        photos.sortedWith(compareByDescending(PhotoEntry::mtime).thenBy(String.CASE_INSENSITIVE_ORDER, PhotoEntry::name))

    /** Display size: a 90/270-degree rotated stream is shown with width and height swapped. */
    fun displaySize(width: Int, height: Int, rotation: Int): Pair<Int, Int> {
        val rot = ((rotation % 360) + 360) % 360
        return if (rot == 90 || rot == 270) height to width else width to height
    }

    fun video(id: String, row: DocRow, meta: Meta) = VideoEntry(
        id = id,
        name = row.name,
        size = maxOf(0, row.size),
        mtime = maxOf(0, row.lastModified),
        durationMs = maxOf(0, meta.durationMs),
        width = meta.width,
        height = meta.height,
    )

    /** Newest first; ties broken by name so the order is stable. */
    fun sortVideos(videos: List<VideoEntry>): List<VideoEntry> =
        videos.sortedWith(compareByDescending(VideoEntry::mtime).thenBy(String.CASE_INSENSITIVE_ORDER, VideoEntry::name))

    /** Metadata/thumbnail cache key: changes whenever the file does. */
    fun cacheKey(docUri: String, size: Long, mtime: Long) = "$docUri|$size|$mtime"

    /** Thumbnail seek: 10% in, capped at 30 s; 0 for clips of a second or less. */
    fun thumbTimeUs(durationMs: Long): Long =
        if (durationMs <= 1000) 0 else minOf(durationMs / 10, 30_000L) * 1000
}

/** Query-parameter parsing for the v2 endpoints: missing/garbage → default, then clamped. */
object Params {
    const val FRAME_W_DEFAULT = 320
    const val FRAME_W_MIN = 160
    const val FRAME_W_MAX = 640
    const val IMAGE_W_DEFAULT = 1920
    const val IMAGE_W_MIN = 16
    const val IMAGE_W_MAX = 3840
    const val SEARCH_LIMIT_DEFAULT = 50
    const val RECENT_LIMIT_DEFAULT = 40
    const val LIMIT_MAX = 200

    /**
     * Frame cache granularity. The spec suggested 10 s, but then t=0 and t=5000 would share one frame;
     * 5 s keeps seek previews distinct at the TV's scrub steps while still bounding the cache.
     */
    const val FRAME_BUCKET_MS = 5_000L

    private fun int(raw: String?, default: Int, min: Int, max: Int) =
        (raw?.trim()?.toLongOrNull()?.coerceIn(min.toLong(), max.toLong())?.toInt() ?: default).coerceIn(min, max)

    fun frameWidth(raw: String?) = int(raw, FRAME_W_DEFAULT, FRAME_W_MIN, FRAME_W_MAX)
    fun imageWidth(raw: String?) = int(raw, IMAGE_W_DEFAULT, IMAGE_W_MIN, IMAGE_W_MAX)
    fun limit(raw: String?, default: Int) = int(raw, default, 1, LIMIT_MAX)
    fun frameTime(raw: String?): Long = raw?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0
    fun frameBucket(tMs: Long): Long = tMs / FRAME_BUCKET_MS * FRAME_BUCKET_MS
}

/** A video found by the tree walk, with its containing folder. */
data class IndexEntry(
    val id: String,
    val treeUri: String,
    val row: DocRow,
    val folderId: String,
    val folderPath: String,
)

/** Search/recent over the tree index; entries of trees that are no longer shared are never returned. */
object IndexQuery {
    private val newestFirst = compareByDescending<IndexEntry> { it.row.lastModified }
        .thenBy(String.CASE_INSENSITIVE_ORDER) { it.row.name }

    fun search(entries: List<IndexEntry>, query: String, limit: Int, trusted: Set<String>): List<IndexEntry> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return entries.filter { it.treeUri in trusted && it.row.name.contains(q, ignoreCase = true) }
            .sortedWith(newestFirst).take(limit)
    }

    fun recent(entries: List<IndexEntry>, limit: Int, trusted: Set<String>): List<IndexEntry> =
        entries.filter { it.treeUri in trusted }.sortedWith(newestFirst).take(limit)
}

/** Image sizing and EXIF orientation helpers. */
object Imaging {
    /** Target size: at most [maxWidth] wide, aspect kept, never upscaled. */
    fun fitWidth(width: Int, height: Int, maxWidth: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0 || width <= maxWidth) return width to height
        return maxWidth to maxOf(1, Math.round(height.toDouble() * maxWidth / width).toInt())
    }

    /** Largest power-of-two sample size that still decodes at least [targetWidth] px wide. */
    fun sampleSize(width: Int, targetWidth: Int): Int {
        var s = 1
        while (width / (s * 2) >= targetWidth) s *= 2
        return s
    }

    /** EXIF orientation (1-8) → (clockwise rotation degrees, then mirror horizontally) — as androidx ExifInterface applies it. */
    fun exif(orientation: Int): Pair<Int, Boolean> = when (orientation) {
        2 -> 0 to true
        3 -> 180 to false
        4 -> 180 to true
        5 -> 90 to true
        6 -> 90 to false
        7 -> 270 to true
        8 -> 270 to false
        else -> 0 to false
    }
}

/** Passes through at most [limit] bytes of [input]. */
class BoundedInputStream(input: InputStream, private var limit: Long) : FilterInputStream(input) {
    override fun read(): Int {
        if (limit <= 0) return -1
        val b = super.read()
        if (b >= 0) limit--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (limit <= 0) return -1
        val n = super.read(b, off, minOf(len.toLong(), limit).toInt())
        if (n > 0) limit -= n
        return n
    }

    override fun skip(n: Long): Long {
        val s = super.skip(minOf(n, limit))
        if (s > 0) limit -= s
        return s
    }

    override fun available(): Int = minOf(super.available().toLong(), limit).toInt()
    override fun markSupported() = false
}
