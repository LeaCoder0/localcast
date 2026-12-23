package io.github.leacoder0.localcast.tv.data

import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import io.github.leacoder0.localcast.protocol.PlayRequest
import io.github.leacoder0.localcast.protocol.VideoEntry

/** Outcome of checking a `POST /play` body. */
sealed interface PlayCheck {
    data class Ok(val request: PlayRequest) : PlayCheck
    data class Bad(val reason: String) : PlayCheck
}

/** Pure rules for the phone-as-remote endpoint — covered by unit tests. */
object RemoteLogic {
    /** Request bodies above this are refused (a PlayRequest is ~300 bytes). */
    const val MAX_BODY_BYTES = 8 * 1024

    /** Ports tried in order when the default is busy; NSD advertises whichever one bound. */
    fun portCandidates(first: Int = LocalcastProtocol.TV_DEFAULT_PORT, count: Int = 5) = (first until first + count).toList()

    /** Service name shown on phones: the TV's user-set device name, else the model. */
    fun serviceName(deviceName: String?, model: String?): String =
        deviceName?.trim()?.takeIf { it.isNotEmpty() } ?: model?.trim()?.takeIf { it.isNotEmpty() } ?: "Android TV"

    private fun ipv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        return IntArray(4) { i ->
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all(Char::isDigit)) return null
            p.toInt().takeIf { it in 0..255 } ?: return null
        }
    }

    /**
     * True for literal LAN addresses only (no DNS lookups, so a hostname can't be pointed elsewhere):
     * IPv4 10/8, 172.16/12, 192.168/16, 169.254/16 link-local, 127/8 loopback (tests);
     * IPv6 ::1, fe80::/10 link-local, fc00::/7 unique-local.
     */
    fun isLanHost(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        ipv4(h)?.let { (a, b) ->
            return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254) || a == 127
        }
        if (!h.contains(':') || !h.all { it.isLetterOrDigit() || it == ':' || it == '.' }) return false
        val l = h.lowercase()
        if (l == "::1") return true
        val first = l.substringBefore(':').ifEmpty { return false }.toIntOrNull(16) ?: return false
        return (first and 0xffc0) == 0xfe80 || (first and 0xfe00) == 0xfc00
    }

    /** Parse and validate a request body. [contentLength] < 0 = unknown. */
    fun check(body: String?, contentLength: Long): PlayCheck {
        if (contentLength > MAX_BODY_BYTES || (body?.length ?: 0) > MAX_BODY_BYTES) return PlayCheck.Bad("body too large")
        if (body.isNullOrBlank()) return PlayCheck.Bad("empty body")
        val req = runCatching { LocalcastProtocol.json.decodeFromString(PlayRequest.serializer(), body) }
            .getOrElse { return PlayCheck.Bad("not a PlayRequest JSON object") }
        return when {
            !isLanHost(req.host) -> PlayCheck.Bad("host must be a LAN address")
            req.port !in 1..65535 -> PlayCheck.Bad("port out of range")
            req.videoId.isBlank() -> PlayCheck.Bad("videoId is empty")
            req.videoId.any { it.isWhitespace() || it == '/' || it == '?' || it == '#' } -> PlayCheck.Bad("videoId has invalid characters")
            else -> PlayCheck.Ok(req.copy(host = req.host.trim().removePrefix("[").removeSuffix("]")))
        }
    }

    /**
     * What to play for [req]: the entry from the folder listing when there is one, else the server's video detail,
     * else what history remembers about this id on that server (so resume keys keep matching), else the request alone.
     */
    fun resolveItem(
        req: PlayRequest,
        listing: List<VideoEntry>?,
        detail: VideoEntry?,
        history: Collection<WatchEntry>,
        server: String,
    ): QueueItem {
        listing?.firstOrNull { it.id == req.videoId }?.let { return it.toQueueItem() }
        detail?.takeIf { it.id == req.videoId }?.let { return it.toQueueItem() }
        history.filter { it.server == server && it.videoId == req.videoId }.maxByOrNull { it.updatedAt }?.let {
            return QueueItem(it.videoId, it.name ?: req.name ?: it.videoId, it.size, it.durationMs)
        }
        return QueueItem(req.videoId, req.name?.takeIf { it.isNotBlank() } ?: "Video from phone", 0, 0)
    }
}

/** What to do with a phone request, given whether the app is on screen and may start activities from the background. */
enum class RemoteLaunch {
    /** Already visible: just switch the player. */
    IN_PLACE,
    /** In the background with "Display over other apps": bring the activity to the front and play. */
    BRING_TO_FRONT,
    /** In the background without it: Android would block the start; load the video paused for later. */
    LOAD_PAUSED,
}

/** The Home hint about "Display over other apps". */
enum class OverlayHint { HIDDEN, BUTTON, ADB_TEXT }

object RemoteLaunchLogic {
    const val ADB_GRANT = "adb shell appops set io.github.leacoder0.localcast.tv SYSTEM_ALERT_WINDOW allow"

    fun decide(visible: Boolean, canDrawOverlays: Boolean): RemoteLaunch = when {
        visible -> RemoteLaunch.IN_PLACE
        canDrawOverlays -> RemoteLaunch.BRING_TO_FRONT
        else -> RemoteLaunch.LOAD_PAUSED
    }

    /** Shown until granted or dismissed; falls back to the adb command when the settings screen doesn't exist. */
    fun hint(canDrawOverlays: Boolean, dismissed: Boolean, settingsScreenMissing: Boolean): OverlayHint = when {
        canDrawOverlays || dismissed -> OverlayHint.HIDDEN
        settingsScreenMissing -> OverlayHint.ADB_TEXT
        else -> OverlayHint.BUTTON
    }
}
