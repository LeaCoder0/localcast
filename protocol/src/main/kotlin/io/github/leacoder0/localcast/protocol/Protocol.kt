package io.github.leacoder0.localcast.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * localcast protocol — spoken by every source (laptop CLI, phone app) and consumed by the TV app.
 *
 * v1 (every server):
 *   GET /api/info             -> [ServerInfo]
 *   GET /api/browse[?dir=ID]  -> [BrowseResponse]   (root listing when `dir` is absent)
 *   GET /media/ID             -> file bytes, single HTTP Range supported (206 / 416)
 *   GET /thumb/ID             -> image/jpeg
 *
 * v2 (optional — a server lists what it supports in [ServerInfo.features]; clients must hide the rest):
 *   GET /api/video/ID                  -> [VideoEntry] with chapters/folder      ([Features.CHAPTERS])
 *   GET /frame/ID?t=MS&w=PX            -> image/jpeg, frame near t (seek preview) ([Features.FRAMES])
 *   GET /api/search?q=TEXT[&limit=N]   -> [VideoListResponse] (folder filled in)  ([Features.SEARCH])
 *   GET /api/recent[?limit=N]          -> [VideoListResponse], newest first       ([Features.RECENT])
 *   GET /image/ID[?w=PX]               -> image/jpeg; photos appear in browse     ([Features.PHOTOS])
 *   GET /hls/ID/index.m3u8 (+segments) -> H.264/AAC HLS transcode, on demand      ([Features.TRANSCODE])
 *   GET /api/subs/ID                   -> [SubtitleListResponse]: sidecar files   ([Features.SUBTITLES])
 *   GET /sub/SUBID                     -> the subtitle file as UTF-8 text         ([Features.SUBTITLES])
 *
 * Servers announce themselves over mDNS/NSD as [SERVICE_TYPE]; TVs accepting remote play announce [TV_SERVICE_TYPE].
 * Ids are opaque, URL-safe strings chosen by the server; clients never parse them.
 */
object LocalcastProtocol {
    const val VERSION = 2

    /** NsdManager form (no trailing `.local.`). */
    const val SERVICE_TYPE = "_localcast._tcp"

    const val LAPTOP_DEFAULT_PORT = 8790
    const val PHONE_DEFAULT_PORT = 8791
    const val TV_DEFAULT_PORT = 8792

    /** TV apps that accept "play this" requests from a phone (see [PlayRequest]). */
    const val TV_SERVICE_TYPE = "_localcast-tv._tcp"

    const val PATH_INFO = "/api/info"
    const val PATH_BROWSE = "/api/browse"
    const val PATH_MEDIA = "/media/"
    const val PATH_THUMB = "/thumb/"
    const val PATH_VIDEO = "/api/video/"
    const val PATH_FRAME = "/frame/"
    const val PATH_SEARCH = "/api/search"
    const val PATH_RECENT = "/api/recent"
    const val PATH_IMAGE = "/image/"
    const val PATH_HLS = "/hls/"
    const val HLS_PLAYLIST = "index.m3u8"
    const val PATH_SUBS = "/api/subs/"
    const val PATH_SUB = "/sub/"

    /** TV control endpoint: POST JSON [PlayRequest]. */
    const val PATH_TV_PLAY = "/play"

    fun hlsUrl(baseUrl: String, id: String) = "$baseUrl$PATH_HLS$id/$HLS_PLAYLIST"

    val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }
}

/** v2 feature flags advertised in [ServerInfo.features]. */
object Features {
    const val CHAPTERS = "chapters"
    const val FRAMES = "frames"
    const val SEARCH = "search"
    const val RECENT = "recent"
    const val PHOTOS = "photos"
    const val TRANSCODE = "transcode"
    const val SUBTITLES = "subtitles"
}

@Serializable
data class ServerInfo(
    val name: String,
    val platform: String,
    val protocol: Int = LocalcastProtocol.VERSION,
    /** v2 capabilities; empty for v1 servers. */
    val features: List<String> = emptyList(),
) {
    fun has(feature: String) = feature in features
}

@Serializable
data class Chapter(
    val title: String,
    val startMs: Long,
    val endMs: Long = 0,
)

@Serializable
data class DirEntry(
    val id: String,
    val name: String,
    /** Number of direct children (sub-dirs + videos); 0 if unknown. */
    val count: Int = 0,
)

@Serializable
data class VideoEntry(
    val id: String,
    val name: String,
    val size: Long,
    /** Last-modified time, epoch millis. */
    val mtime: Long,
    val durationMs: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    /** Only from `/api/video/ID`. */
    val chapters: List<Chapter>? = null,
    /** Containing folder; filled by `/api/video`, `/api/search` and `/api/recent` (null in browse). */
    val folderId: String? = null,
    /** Human-readable folder path, e.g. "Videos/Camera"; same endpoints as [folderId]. */
    val folderPath: String? = null,
)

@Serializable
data class PhotoEntry(
    val id: String,
    val name: String,
    val size: Long,
    val mtime: Long,
    val width: Int = 0,
    val height: Int = 0,
)

@Serializable
data class BrowseResponse(
    val dirs: List<DirEntry> = emptyList(),
    val videos: List<VideoEntry> = emptyList(),
    /** v2, [Features.PHOTOS] only; oldest first is NOT implied — clients sort. */
    val photos: List<PhotoEntry> = emptyList(),
)

@Serializable
data class VideoListResponse(
    val videos: List<VideoEntry> = emptyList(),
)

/** A sidecar subtitle file found next to a video (see [Subtitles] for the matching rules). */
@Serializable
data class SubtitleEntry(
    /** Fetch with `GET /sub/ID`. */
    val id: String,
    /** File name, e.g. "Movie.en.srt" (or "Subs/2_English.srt" when it sits in a subtitle sub-folder). */
    val name: String,
    /** "srt", "vtt", "ass" or "ssa". */
    val format: String,
    /** True when the name matches the video (same stem, or a Subs/<stem>/ folder); false = just in the same folder. */
    val matched: Boolean = true,
)

@Serializable
data class SubtitleListResponse(
    val subs: List<SubtitleEntry> = emptyList(),
)

/** Phone -> TV: "play this video from that server". */
@Serializable
data class PlayRequest(
    val host: String,
    val port: Int,
    val videoId: String,
    /** Shown on the TV while it connects; optional. */
    val name: String? = null,
    /** Optional queue context: the folder the video came from, so the TV can offer Next. */
    val folderId: String? = null,
)

/** Inclusive byte range, as served in a `206 Partial Content` response. */
data class ByteRange(val start: Long, val end: Long) {
    val length: Long get() = end - start + 1
    fun contentRange(size: Long) = "bytes $start-$end/$size"

    class Unsatisfiable(header: String) : IllegalArgumentException("unsatisfiable range: $header")

    companion object {
        private val RE = Regex("""\s*bytes=(\d*)-(\d*)\s*""")

        /**
         * Parse a single-range `Range` header against a resource of [size] bytes.
         * Returns null when there is no header (serve the whole file).
         * Throws [Unsatisfiable] for malformed, multi-range or out-of-bounds headers (-> 416).
         */
        fun parse(header: String?, size: Long): ByteRange? {
            if (header.isNullOrEmpty()) return null
            val m = RE.matchEntire(header) ?: throw Unsatisfiable(header)
            val (a, b) = m.destructured
            if (a.isEmpty() && b.isEmpty()) throw Unsatisfiable(header)
            if (a.isEmpty()) {
                val n = b.toLongOrNull() ?: throw Unsatisfiable(header)
                if (n == 0L || size == 0L) throw Unsatisfiable(header)
                return ByteRange(maxOf(0, size - n), size - 1)
            }
            val start = a.toLongOrNull() ?: throw Unsatisfiable(header)
            val end = if (b.isEmpty()) size - 1 else b.toLongOrNull() ?: throw Unsatisfiable(header)
            if (start >= size || end < start) throw Unsatisfiable(header)
            return ByteRange(start, minOf(end, size - 1))
        }
    }
}
