package io.github.leacoder0.localcast.tv.data

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** `localcast://play?...` — used by Watch Next entries to resume a video in the app. Pure; unit-tested. */
data class PlayLink(
    val server: String,
    val host: String,
    val port: Int,
    val videoId: String,
    val name: String,
    val size: Long,
    val durationMs: Long,
    val folderId: String? = null,
) {
    fun toUri(): String {
        fun e(s: String) = URLEncoder.encode(s, "UTF-8")
        val q = buildList {
            add("server=${e(server)}"); add("host=${e(host)}"); add("port=$port"); add("id=${e(videoId)}")
            add("name=${e(name)}"); add("size=${this@PlayLink.size}"); add("dur=$durationMs")
            folderId?.let { add("folder=${e(it)}") }
        }
        return "$SCHEME://$HOST?${q.joinToString("&")}"
    }

    companion object {
        const val SCHEME = "localcast"
        const val HOST = "play"

        fun parse(uri: String?): PlayLink? {
            if (uri == null) return null
            val u = runCatching { URI(uri) }.getOrNull() ?: return null
            if (u.scheme != SCHEME || u.host != HOST) return null
            val q = u.rawQuery?.split('&')?.mapNotNull {
                val k = it.substringBefore('=', "").ifEmpty { return@mapNotNull null }
                k to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }?.toMap() ?: return null
            return PlayLink(
                server = q["server"] ?: return null,
                host = q["host"] ?: return null,
                port = q["port"]?.toIntOrNull() ?: return null,
                videoId = q["id"] ?: return null,
                name = q["name"].orEmpty(),
                size = q["size"]?.toLongOrNull() ?: 0,
                durationMs = q["dur"]?.toLongOrNull() ?: 0,
                folderId = q["folder"],
            )
        }

        fun of(e: WatchEntry) = PlayLink(e.server, e.host, e.port, e.videoId, e.name.orEmpty(), e.size, e.durationMs, e.folderId)
    }
}

/** What the Watch Next sync must do, given the desired row and the programs already published. Pure; unit-tested. */
data class WatchNextPlan(val insert: List<WatchEntry>, val update: List<Pair<Long, WatchEntry>>, val delete: List<Pair<String, Long>>)

object WatchNextLogic {
    /** [published]: entry key -> program id. */
    fun plan(desired: List<WatchEntry>, published: Map<String, Long>): WatchNextPlan {
        val want = desired.associateBy { it.key }
        return WatchNextPlan(
            insert = desired.filter { it.key !in published },
            update = desired.mapNotNull { e -> published[e.key]?.let { it to e } },
            delete = published.filterKeys { it !in want }.toList(),
        )
    }
}
