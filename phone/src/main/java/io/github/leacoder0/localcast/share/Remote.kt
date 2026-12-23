package io.github.leacoder0.localcast.share

import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import io.github.leacoder0.localcast.protocol.PlayRequest
import io.github.leacoder0.localcast.protocol.VideoEntry
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** A TV that accepts `POST /play` (found via NSD `_localcast-tv._tcp`, or added by IP). */
data class Tv(
    /** Stable identity: the NSD service name, or "host:port" for manual entries. */
    val key: String,
    val name: String,
    val host: String,
    val port: Int,
) {
    val address get() = "$host:$port"
}

/** How the picker should look for the TVs currently known. */
sealed interface TvChoice {
    data object None : TvChoice

    /** Exactly one TV: one-tap confirm. */
    data class Confirm(val tv: Tv) : TvChoice

    /** Several TVs: a list with [preselected] (last used, else the first) highlighted. */
    data class Pick(val tvs: List<Tv>, val preselected: Tv) : TvChoice
}

/** Result of `POST /play`. */
sealed interface PlayOutcome {
    data class Http(val code: Int, val body: String) : PlayOutcome
    data class Failed(val error: Throwable) : PlayOutcome
}

/** Pure phone-as-remote logic (unit-tested). */
object Remote {
    /** The request the TV needs to stream [video] from this phone's own server at [host]:[port]. */
    fun request(host: String, port: Int, video: VideoEntry, folderId: String?): PlayRequest =
        PlayRequest(host = host, port = port, videoId = video.id, name = video.name, folderId = folderId)

    fun requestJson(r: PlayRequest): String = LocalcastProtocol.json.encodeToString(PlayRequest.serializer(), r)

    /** TVs sorted for display: last used first, then by name. */
    fun sorted(tvs: Collection<Tv>, lastKey: String?): List<Tv> =
        tvs.sortedWith(compareByDescending<Tv> { it.key == lastKey }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })

    fun choice(tvs: Collection<Tv>, lastKey: String?): TvChoice {
        val list = sorted(tvs, lastKey)
        return when (list.size) {
            0 -> TvChoice.None
            1 -> TvChoice.Confirm(list[0])
            else -> TvChoice.Pick(list, list[0])
        }
    }

    /** Null on success (202), else a sentence for the user. */
    fun errorMessage(outcome: PlayOutcome, tvName: String): String? = when (outcome) {
        is PlayOutcome.Http -> when (outcome.code) {
            202, 200, 204 -> null
            400 -> "$tvName rejected the request" + errorDetail(outcome.body)
            404 -> "$tvName doesn't support playing from a phone (update the TV app)"
            in 500..599 -> "$tvName had an internal error (${outcome.code})" + errorDetail(outcome.body)
            else -> "$tvName answered ${outcome.code}" + errorDetail(outcome.body)
        }
        is PlayOutcome.Failed -> when (val e = outcome.error) {
            is SocketTimeoutException -> "$tvName didn't answer in time; is the TV app open?"
            is ConnectException -> "Couldn't connect to $tvName; is the TV app running?"
            is NoRouteToHostException -> "$tvName isn't reachable; are you on the same Wi-Fi?"
            is UnknownHostException -> "Unknown address for $tvName"
            is InterruptedIOException -> "$tvName didn't answer in time; is the TV app open?"
            else -> "Couldn't reach $tvName: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** `{"error":"..."}` → ": ...", plain text → ": text", nothing → "". */
    private fun errorDetail(body: String): String {
        val b = body.trim()
        if (b.isEmpty()) return ""
        val msg = runCatching {
            (LocalcastProtocol.json.parseToJsonElement(b) as? kotlinx.serialization.json.JsonObject)
                ?.get("error")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        }.getOrNull() ?: b
        return ": " + msg.take(120)
    }

    /** "host", "host:port" or "[v6]:port" → (host, port); default port [LocalcastProtocol.TV_DEFAULT_PORT]. */
    fun parseAddress(raw: String): Pair<String, Int>? {
        val s = raw.trim().removePrefix("http://").trimEnd('/')
        if (s.isEmpty()) return null
        val (host, portStr) = when {
            s.startsWith("[") -> s.substringAfter('[').substringBefore(']') to s.substringAfter("]", "").removePrefix(":")
            s.count { it == ':' } == 1 -> s.substringBefore(':') to s.substringAfter(':')
            else -> s to ""
        }
        if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' }) return null
        val port = if (portStr.isEmpty()) LocalcastProtocol.TV_DEFAULT_PORT else portStr.toIntOrNull() ?: return null
        return if (port in 1..65535) host to port else null
    }

    /** "1:05:07" / "4:09" from millis; "" when unknown. */
    fun duration(ms: Long): String {
        if (ms <= 0) return ""
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }
}
