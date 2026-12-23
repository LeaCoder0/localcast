package io.github.leacoder0.localcast.tv.data

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.concurrent.Executors

/** One video the TV has played (or queued as "next episode"). Persisted as JSON. */
@Serializable
data class WatchEntry(
    /** [ResumePolicy.key]: `server|videoId|size`. */
    val key: String,
    val server: String,
    val host: String = "",
    val port: Int = 0,
    val videoId: String,
    /** Null for entries migrated from v1 (`resume.xml` had no names) until the video is played again. */
    val name: String? = null,
    val size: Long = 0,
    val durationMs: Long = 0,
    val positionMs: Long = 0,
    val updatedAt: Long = 0,
    val watched: Boolean = false,
    val folderId: String? = null,
    val folderName: String? = null,
    /** Suggested next episode (finished the previous one, not started yet). */
    val upNext: Boolean = false,
    /** Removed from Continue watching by the user (until it is played again). */
    val dismissed: Boolean = false,
)

/** What the player knows about the video it is saving. */
data class WatchMeta(
    val server: String,
    val host: String,
    val port: Int,
    val videoId: String,
    val name: String,
    val size: Long,
    val durationMs: Long,
    val folderId: String?,
    val folderName: String?,
) {
    val key get() = ResumePolicy.key(server, videoId, size)
}

/** Pure WatchHistory rules — covered by unit tests. */
object WatchLogic {
    /** Parse a v1 `resume.xml` entry (`server|id|size` -> `pos,dur`). Null if it can't be understood. */
    fun parseLegacy(key: String, value: String?, now: Long): WatchEntry? {
        val sizeSep = key.lastIndexOf('|')
        if (sizeSep <= 0) return null
        val idSep = key.lastIndexOf('|', sizeSep - 1)
        if (idSep <= 0) return null
        val size = key.substring(sizeSep + 1).toLongOrNull() ?: return null
        val id = key.substring(idSep + 1, sizeSep).ifEmpty { return null }
        val server = key.substring(0, idSep)
        val pos = value?.substringBefore(',')?.toLongOrNull() ?: return null
        val dur = value.substringAfter(',', "").toLongOrNull() ?: 0
        return WatchEntry(key = key, server = server, videoId = id, size = size, durationMs = dur, positionMs = pos, updatedAt = now)
    }

    private fun base(old: WatchEntry?, m: WatchMeta, now: Long) = (old ?: WatchEntry(key = m.key, server = m.server, videoId = m.videoId)).copy(
        server = m.server,
        host = m.host,
        port = m.port,
        name = m.name,
        size = m.size,
        durationMs = if (m.durationMs > 0) m.durationMs else old?.durationMs ?: 0,
        folderId = m.folderId ?: old?.folderId,
        folderName = m.folderName ?: old?.folderName,
        updatedAt = now,
        dismissed = false,
    )

    /** Periodic / exit save. ≥95% counts as watched (position cleared), like the v1 resume rules. */
    fun record(old: WatchEntry?, m: WatchMeta, positionMs: Long, durationMs: Long, now: Long): WatchEntry {
        val b = base(old, m.copy(durationMs = if (durationMs > 0) durationMs else m.durationMs), now)
        return if (ResumePolicy.isWatched(positionMs, durationMs)) b.copy(watched = true, positionMs = 0, upNext = false)
        else b.copy(positionMs = ResumePolicy.toStore(positionMs, durationMs) ?: 0, upNext = false)
    }

    /** The video ended (or crossed 95%). */
    fun finished(old: WatchEntry?, m: WatchMeta, now: Long) = base(old, m, now).copy(watched = true, positionMs = 0, upNext = false)

    /** Queue the next episode for Continue watching, unless it was already watched or is in progress. */
    fun queueNext(old: WatchEntry?, next: WatchMeta, now: Long): WatchEntry? {
        if (old != null && (old.watched || old.positionMs > 0)) return null
        return base(old, next, now).copy(upNext = true, positionMs = 0)
    }

    /** Continue watching: in progress or queued next episode, not dismissed, known name; most recent first. */
    fun continueRow(entries: Collection<WatchEntry>): List<WatchEntry> =
        entries.filter { !it.dismissed && it.name != null && (it.positionMs > 0 || it.upNext) }
            .sortedByDescending { it.updatedAt }

    /** Resume position for the player (0 when watched / unknown). */
    fun resumePosition(e: WatchEntry?): Long? = e?.positionMs?.takeIf { it > 0 }
}

/**
 * JSON-file watch history (replaces v1 `ResumeStore`). In-memory map + atomic writes on a background thread.
 * Migrates v1 `resume.xml` once.
 */
class WatchHistory(private val context: Context) {
    private val file = AtomicFile(File(context.filesDir, "watch_history.json"))
    private val io = Executors.newSingleThreadExecutor()
    private val _entries = MutableStateFlow<Map<String, WatchEntry>>(emptyMap())
    val entries: StateFlow<Map<String, WatchEntry>> = _entries
    private val serializer = ListSerializer(WatchEntry.serializer())

    init {
        _entries.value = load()
    }

    private fun load(): Map<String, WatchEntry> {
        val f = file.baseFile
        if (f.exists()) {
            return runCatching {
                LocalcastProtocol.json.decodeFromString(serializer, file.readFully().decodeToString()).associateBy { it.key }
            }.onFailure { Log.w(TAG, "history unreadable, starting empty", it) }.getOrDefault(emptyMap())
        }
        // One-time migration from the v1 SharedPreferences store.
        val prefs = context.getSharedPreferences("resume", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val migrated = prefs.all.mapNotNull { (k, v) -> WatchLogic.parseLegacy(k, v as? String, now) }.associateBy { it.key }
        Log.i(TAG, "migrated ${migrated.size} v1 resume entries")
        write(migrated)
        prefs.edit().clear().apply()
        return migrated
    }

    private fun write(map: Map<String, WatchEntry>) {
        val out = file.startWrite()
        try {
            out.write(LocalcastProtocol.json.encodeToString(serializer, map.values.toList()).toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            Log.w(TAG, "history write failed", e)
        }
    }

    @Synchronized
    private fun update(fn: (Map<String, WatchEntry>) -> Map<String, WatchEntry>) {
        val next = fn(_entries.value)
        if (next == _entries.value) return
        _entries.value = next
        io.execute { write(next) }
    }

    operator fun get(key: String): WatchEntry? = _entries.value[key]

    fun resumePosition(key: String): Long? = WatchLogic.resumePosition(this[key])

    fun record(m: WatchMeta, positionMs: Long, durationMs: Long) =
        update { it + (m.key to WatchLogic.record(it[m.key], m, positionMs, durationMs, System.currentTimeMillis())) }

    fun finished(m: WatchMeta, next: WatchMeta?) = update { map ->
        val now = System.currentTimeMillis()
        var out = map + (m.key to WatchLogic.finished(map[m.key], m, now))
        if (next != null) WatchLogic.queueNext(map[next.key], next, now + 1)?.let { out = out + (next.key to it) }
        out
    }

    fun dismiss(key: String) = update { m -> m[key]?.let { m + (key to it.copy(dismissed = true)) } ?: m }

    private companion object { const val TAG = "LocalcastHistory" }
}
