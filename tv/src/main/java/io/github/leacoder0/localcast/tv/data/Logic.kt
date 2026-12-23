package io.github.leacoder0.localcast.tv.data

import io.github.leacoder0.localcast.protocol.LocalcastProtocol

/** Pure helpers (no Android deps) — covered by unit tests. */

/** `m:ss` below an hour, `h:mm:ss` above; negative/unknown -> `0:00`. */
fun formatDuration(ms: Long): String {
    val total = (ms.coerceAtLeast(0)) / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** A source server, identified by host:port. */
data class HostPort(val host: String, val port: Int) {
    /** IPv6 literals need brackets in URLs. */
    val baseUrl: String get() = if (host.contains(':')) "http://[$host]:$port" else "http://$host:$port"
    val key: String get() = "$host:$port"
}

/**
 * Parse user input like `192.168.1.100`, `192.168.1.100:8791`, `http://nas.local:8790/`.
 * Returns null when the input is not a usable host[:port].
 */
fun parseHostPort(input: String, defaultPort: Int = LocalcastProtocol.LAPTOP_DEFAULT_PORT): HostPort? {
    var s = input.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
    if (s.isEmpty() || s.contains('/') || s.contains(' ')) return null
    var port = defaultPort
    if (s.startsWith("[")) { // [v6]:port
        val close = s.indexOf(']')
        if (close < 0) return null
        val rest = s.substring(close + 1)
        if (rest.isNotEmpty()) {
            port = rest.removePrefix(":").toIntOrNull() ?: return null
        }
        s = s.substring(1, close)
    } else if (s.count { it == ':' } == 1) {
        port = s.substringAfter(':').toIntOrNull() ?: return null
        s = s.substringBefore(':')
    }
    if (s.isEmpty() || port !in 1..65535) return null
    return HostPort(s, port)
}

/** Resume bookkeeping rules. */
object ResumePolicy {
    /** Fraction after which a video counts as watched and its resume point is cleared. */
    const val WATCHED_FRACTION = 0.95

    fun key(serverName: String, videoId: String, size: Long) = "$serverName|$videoId|$size"

    fun isWatched(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0 && positionMs >= durationMs * WATCHED_FRACTION

    /** Position to persist, or null to clear the entry. */
    fun toStore(positionMs: Long, durationMs: Long): Long? =
        if (positionMs <= 0 || isWatched(positionMs, durationMs)) null else positionMs

    /** Where to start playback given a saved position. */
    fun startPosition(savedMs: Long?, durationMs: Long): Long =
        if (savedMs == null || savedMs <= 0 || isWatched(savedMs, durationMs)) 0 else savedMs

    /** 0..1 for the progress bar, or null when there is nothing to show. */
    fun progress(savedMs: Long?, durationMs: Long): Float? {
        if (savedMs == null || savedMs <= 0 || durationMs <= 0) return null
        if (isWatched(savedMs, durationMs)) return null
        return (savedMs.toFloat() / durationMs).coerceIn(0f, 1f)
    }
}
