package io.github.leacoder0.localcast.share

import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import io.github.leacoder0.localcast.protocol.PlayRequest
import io.github.leacoder0.localcast.protocol.ServerInfo
import java.net.HttpURLConnection
import java.net.URL

/** Blocking HTTP client for a TV's control endpoints (plain java.net; call off the main thread). */
class TvClient(private val connectTimeoutMs: Int = 4000, private val readTimeoutMs: Int = 6000) {

    /** `GET /api/info`, or null if it isn't a reachable localcast TV. */
    fun info(host: String, port: Int): ServerInfo? = runCatching {
        val c = open(host, port, LocalcastProtocol.PATH_INFO)
        try {
            if (c.responseCode != 200) return null
            LocalcastProtocol.json.decodeFromString(ServerInfo.serializer(), c.inputStream.bufferedReader().readText())
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    /** `POST /play` with [request] as JSON. Never throws. */
    fun play(tv: Tv, request: PlayRequest): PlayOutcome = try {
        val c = open(tv.host, tv.port, LocalcastProtocol.PATH_TV_PLAY)
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            val body = Remote.requestJson(request).toByteArray(Charsets.UTF_8)
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            PlayOutcome.Http(code, text)
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        PlayOutcome.Failed(e)
    }

    private fun open(host: String, port: Int, path: String): HttpURLConnection {
        val h = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host // IPv6 literal
        return (URL("http://$h:$port$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            useCaches = false
        }
    }
}
