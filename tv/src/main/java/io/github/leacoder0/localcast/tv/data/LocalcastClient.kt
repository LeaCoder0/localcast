package io.github.leacoder0.localcast.tv.data

import io.github.leacoder0.localcast.protocol.BrowseResponse
import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import io.github.leacoder0.localcast.protocol.ServerInfo
import io.github.leacoder0.localcast.protocol.SubtitleEntry
import io.github.leacoder0.localcast.protocol.SubtitleListResponse
import io.github.leacoder0.localcast.protocol.VideoEntry
import io.github.leacoder0.localcast.protocol.VideoListResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** Minimal JSON client for the localcast protocol. Uses a short connect timeout; callers add [withWake]. */
class LocalcastClient(private val http: OkHttpClient) {

    suspend fun info(hp: HostPort): ServerInfo =
        LocalcastProtocol.json.decodeFromString(ServerInfo.serializer(), get(hp.baseUrl + LocalcastProtocol.PATH_INFO))

    suspend fun browse(hp: HostPort, dir: String?): BrowseResponse {
        val url = (hp.baseUrl + LocalcastProtocol.PATH_BROWSE).toHttpUrl().newBuilder()
            .apply { if (dir != null) addQueryParameter("dir", dir) }
            .build().toString()
        return LocalcastProtocol.json.decodeFromString(BrowseResponse.serializer(), get(url))
    }

    /** v2 `search` feature. */
    suspend fun search(hp: HostPort, q: String, limit: Int = 50): List<VideoEntry> {
        val url = (hp.baseUrl + LocalcastProtocol.PATH_SEARCH).toHttpUrl().newBuilder()
            .addQueryParameter("q", q).addQueryParameter("limit", limit.toString()).build().toString()
        return LocalcastProtocol.json.decodeFromString(VideoListResponse.serializer(), get(url)).videos
    }

    /** v2 `recent` feature: newest videos across the source. */
    suspend fun recent(hp: HostPort, limit: Int = 20): List<VideoEntry> {
        val url = (hp.baseUrl + LocalcastProtocol.PATH_RECENT).toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.toString()).build().toString()
        return LocalcastProtocol.json.decodeFromString(VideoListResponse.serializer(), get(url)).videos
    }

    /** v2 detail (chapters, folder); only call when the server advertises `chapters`. */
    suspend fun video(hp: HostPort, id: String): VideoEntry =
        LocalcastProtocol.json.decodeFromString(VideoEntry.serializer(), get(hp.baseUrl + LocalcastProtocol.PATH_VIDEO + id))

    /** v2 `subtitles` feature: sidecar subtitle files for a video. */
    suspend fun subtitles(hp: HostPort, videoId: String): List<SubtitleEntry> =
        LocalcastProtocol.json.decodeFromString(SubtitleListResponse.serializer(), get(hp.baseUrl + LocalcastProtocol.PATH_SUBS + videoId)).subs

    private suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw HttpStatusException(r.code, url)
            r.body?.string() ?: throw IOException("empty body from $url")
        }
    }

    companion object {
        fun mediaUrl(hp: HostPort, id: String) = hp.baseUrl + LocalcastProtocol.PATH_MEDIA + id
        fun thumbUrl(hp: HostPort, id: String) = hp.baseUrl + LocalcastProtocol.PATH_THUMB + id
        fun subtitleUrl(hp: HostPort, id: String) = hp.baseUrl + LocalcastProtocol.PATH_SUB + id
        fun hlsUrl(hp: HostPort, id: String) = LocalcastProtocol.hlsUrl(hp.baseUrl, id)
        fun imageUrl(hp: HostPort, id: String, width: Int = 1920) = "${hp.baseUrl}${LocalcastProtocol.PATH_IMAGE}$id?w=$width"
    }
}
