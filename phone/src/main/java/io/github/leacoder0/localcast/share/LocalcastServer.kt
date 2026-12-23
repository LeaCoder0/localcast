package io.github.leacoder0.localcast.share

import io.github.leacoder0.localcast.protocol.BrowseResponse
import io.github.leacoder0.localcast.protocol.ByteRange
import io.github.leacoder0.localcast.protocol.Features
import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import io.github.leacoder0.localcast.protocol.ServerInfo
import io.github.leacoder0.localcast.protocol.SubtitleListResponse
import io.github.leacoder0.localcast.protocol.Subtitles
import io.github.leacoder0.localcast.protocol.VideoEntry
import io.github.leacoder0.localcast.protocol.VideoListResponse
import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.util.logging.Level
import java.util.logging.Logger

/**
 * localcast protocol v1 + the v2 features the [library] implements, over NanoHTTPD (thread per request). Mirrors the laptop server
 * (`localcast.py`): same paths, JSON shapes, Range/416/404 behaviour and headers.
 */
class LocalcastServer(
    port: Int,
    private val library: VideoLibrary,
    private val name: () -> String,
    hostname: String? = null,
) : NanoHTTPD(hostname, port) {

    override fun serve(session: IHTTPSession): Response {
        val head = session.method == Method.HEAD
        if (session.method != Method.GET && !head) return error(Response.Status.METHOD_NOT_ALLOWED, "method not allowed", head)
        return try {
            route(session, head)
        } catch (e: Exception) {
            LOG.log(Level.WARNING, "localcast: ${session.method} ${session.uri} failed", e)
            error(Response.Status.INTERNAL_ERROR, "internal error: ${e.javaClass.simpleName}", head)
        }
    }

    private fun route(session: IHTTPSession, head: Boolean): Response {
        val path = session.uri ?: "/"
        return when {
            path == LocalcastProtocol.PATH_INFO ->
                json(
                    LocalcastProtocol.json.encodeToString(
                        ServerInfo.serializer(), ServerInfo(name(), PLATFORM, features = library.features),
                    ),
                    head,
                )

            path == LocalcastProtocol.PATH_BROWSE -> {
                val dir = session.parameters["dir"]?.firstOrNull()
                val res = if (dir.isNullOrEmpty()) BrowseResponse(dirs = library.roots()) else library.browse(dir)
                if (res == null) error(Response.Status.NOT_FOUND, "no such dir", head)
                else json(LocalcastProtocol.json.encodeToString(BrowseResponse.serializer(), res), head)
            }

            path.startsWith(LocalcastProtocol.PATH_MEDIA) ->
                media(path.removePrefix(LocalcastProtocol.PATH_MEDIA), session.headers["range"], head)

            path.startsWith(LocalcastProtocol.PATH_THUMB) -> {
                val bytes = path.removePrefix(LocalcastProtocol.PATH_THUMB).takeIf { it.isNotEmpty() }?.let(library::thumbnail)
                if (bytes == null) error(Response.Status.NOT_FOUND, "no such video", head)
                else bytes(Response.Status.OK, "image/jpeg", bytes, head).apply {
                    addHeader("Cache-Control", "max-age=86400")
                }
            }

            // ---------------------------------------------------------------- v2

            path.startsWith(LocalcastProtocol.PATH_FRAME) && has(Features.FRAMES) -> {
                val id = path.removePrefix(LocalcastProtocol.PATH_FRAME)
                val t = Params.frameTime(param(session, "t"))
                val w = Params.frameWidth(param(session, "w"))
                jpeg(id.takeIf { it.isNotEmpty() }?.let { library.frame(it, t, w) }, head)
            }

            path == LocalcastProtocol.PATH_SEARCH && has(Features.SEARCH) -> {
                val q = param(session, "q")?.trim()
                if (q.isNullOrEmpty()) error(Response.Status.BAD_REQUEST, "missing q", head)
                else videoList(library.search(q, Params.limit(param(session, "limit"), Params.SEARCH_LIMIT_DEFAULT)), head)
            }

            path == LocalcastProtocol.PATH_RECENT && has(Features.RECENT) ->
                videoList(library.recent(Params.limit(param(session, "limit"), Params.RECENT_LIMIT_DEFAULT)), head)

            path.startsWith(LocalcastProtocol.PATH_IMAGE) && has(Features.PHOTOS) -> {
                val id = path.removePrefix(LocalcastProtocol.PATH_IMAGE)
                val w = Params.imageWidth(param(session, "w"))
                jpeg(id.takeIf { it.isNotEmpty() }?.let { library.image(it, w) }, head)
            }

            path.startsWith(LocalcastProtocol.PATH_VIDEO) -> {
                val v = path.removePrefix(LocalcastProtocol.PATH_VIDEO).takeIf { it.isNotEmpty() }?.let(library::video)
                if (v == null) error(Response.Status.NOT_FOUND, "no such video", head)
                else json(LocalcastProtocol.json.encodeToString(VideoEntry.serializer(), v), head)
            }

            path.startsWith(LocalcastProtocol.PATH_SUBS) && has(Features.SUBTITLES) -> {
                val subs = path.removePrefix(LocalcastProtocol.PATH_SUBS).takeIf { it.isNotEmpty() }?.let(library::subtitles)
                if (subs == null) error(Response.Status.NOT_FOUND, "no such video", head)
                else json(LocalcastProtocol.json.encodeToString(SubtitleListResponse.serializer(), SubtitleListResponse(subs)), head)
            }

            path.startsWith(LocalcastProtocol.PATH_SUB) && has(Features.SUBTITLES) -> {
                val sub = path.removePrefix(LocalcastProtocol.PATH_SUB).takeIf { it.isNotEmpty() }?.let(library::subtitle)
                if (sub == null) error(Response.Status.NOT_FOUND, "no such subtitle", head)
                else bytes(Response.Status.OK, Subtitles.mimeType(sub.second) + "; charset=utf-8", sub.first.toByteArray(Charsets.UTF_8), head)
            }

            else -> error(Response.Status.NOT_FOUND, "not found", head)
        }
    }

    private fun has(feature: String) = feature in library.features

    private fun param(session: IHTTPSession, key: String): String? = session.parameters[key]?.firstOrNull()

    private fun videoList(videos: List<VideoEntry>, head: Boolean) =
        json(LocalcastProtocol.json.encodeToString(VideoListResponse.serializer(), VideoListResponse(videos)), head)

    private fun jpeg(bytes: ByteArray?, head: Boolean): Response =
        if (bytes == null) error(Response.Status.NOT_FOUND, "not found", head)
        else bytes(Response.Status.OK, "image/jpeg", bytes, head).apply { addHeader("Cache-Control", "max-age=86400") }

    private fun media(rawId: String, rangeHeader: String?, head: Boolean): Response {
        val file = rawId.takeIf { it.isNotEmpty() }?.let(library::media)
            ?: return error(Response.Status.NOT_FOUND, "no such video", head)
        var handedOff = false
        try {
            val size = file.size
            val range = try {
                ByteRange.parse(rangeHeader, size)
            } catch (_: ByteRange.Unsatisfiable) {
                return empty(Response.Status.RANGE_NOT_SATISFIABLE, null).apply {
                    addHeader("Content-Range", "bytes */$size")
                }
            }
            val start = range?.start ?: 0L
            val length = range?.length ?: size
            val status = if (range != null) Response.Status.PARTIAL_CONTENT else Response.Status.OK
            val res = if (head || length == 0L) {
                headLike(status, file.mime, length)
            } else {
                handedOff = true
                newFixedLengthResponse(status, file.mime, file.open(start, length), length)
            }
            res.addHeader("Accept-Ranges", "bytes")
            range?.let { res.addHeader("Content-Range", it.contentRange(size)) }
            return res
        } finally {
            if (!handedOff) file.close()
        }
    }

    // ---------------------------------------------------------------- responses

    private fun json(body: String, head: Boolean) =
        bytes(Response.Status.OK, MIME_JSON, body.toByteArray(Charsets.UTF_8), head)

    private fun error(status: Response.Status, msg: String, head: Boolean): Response {
        val body = buildJsonObject { put("error", msg) }.toString()
        return bytes(status, MIME_JSON, body.toByteArray(Charsets.UTF_8), head)
    }

    private fun bytes(status: Response.Status, mime: String, body: ByteArray, head: Boolean): Response =
        if (head) headLike(status, mime, body.size.toLong())
        else newFixedLengthResponse(status, mime, ByteArrayInputStream(body), body.size.toLong())

    /**
     * NanoHTTPD writes the body even for HEAD, so HEAD responses get an empty stream while still advertising
     * the real Content-Length (NanoHTTPD stops at EOF of the stream).
     */
    private fun headLike(status: Response.Status, mime: String?, length: Long): Response =
        newFixedLengthResponse(status, mime, ByteArrayInputStream(ByteArray(0)), length)

    private fun empty(status: Response.Status, mime: String?): Response =
        newFixedLengthResponse(status, mime, ByteArrayInputStream(ByteArray(0)), 0)

    /** Like the laptop server: never gzip (keeps Content-Length exact, avoids chunked JSON). */
    override fun useGzipWhenAccepted(r: Response) = false

    companion object {
        const val PLATFORM = "android"
        const val MIME_JSON = "application/json"
        private val LOG: Logger = Logger.getLogger(LocalcastServer::class.java.name)
    }
}
