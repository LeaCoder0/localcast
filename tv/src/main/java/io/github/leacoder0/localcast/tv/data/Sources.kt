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

/** A source the TV has seen (discovered or added by IP). Persisted so it shows as "Sleeping" when it's away. */
@Serializable
data class SavedSource(
    /** Server name from `/api/info`; empty until a manually added address first answers. */
    val name: String = "",
    val host: String,
    val port: Int,
    val lastSeen: Long = 0,
    val manual: Boolean = false,
    val features: List<String> = emptyList(),
) {
    val hp get() = HostPort(host, port)
    /** Stable identity: the server name once known (it survives DHCP address changes), else host:port. */
    val id get() = name.ifBlank { hp.key }
    val label get() = name.ifBlank { host }
}

/** Pure source rules — covered by unit tests. */
object SourceLogic {
    /** Health-check backoff while a source is sleeping: 5, 10, 20, then every 30 s. */
    fun backoffMs(failures: Int): Long = when {
        failures <= 1 -> 5_000
        failures == 2 -> 10_000
        failures == 3 -> 20_000
        else -> 30_000
    }

    /**
     * Record that [hp] answered as [name] (or was added by hand when [name] is null).
     * Same name -> same source (address updated); same address -> same source (name filled in).
     */
    fun upsert(
        list: List<SavedSource>,
        hp: HostPort,
        name: String?,
        now: Long,
        manual: Boolean = false,
        features: List<String>? = null,
    ): List<SavedSource> {
        val byName = name?.takeIf { it.isNotBlank() }?.let { n -> list.firstOrNull { it.name == n } }
        val byAddr = list.firstOrNull { it.hp == hp }
        val old = byName ?: byAddr
        val merged = SavedSource(
            name = name?.takeIf { it.isNotBlank() } ?: old?.name.orEmpty(),
            host = hp.host,
            port = hp.port,
            lastSeen = if (name != null) now else old?.lastSeen ?: 0,
            manual = manual || old?.manual == true || byAddr?.manual == true,
            features = features ?: old?.features.orEmpty(),
        )
        // Drop both matches (they may be two records of the same server), keep order stable.
        val rest = list.filter { it !== byName && it !== byAddr }
        val idx = list.indexOfFirst { it === byName || it === byAddr }.takeIf { it >= 0 } ?: list.size
        return rest.toMutableList().apply { add(idx.coerceAtMost(size), merged) }
    }

    fun remove(list: List<SavedSource>, id: String) = list.filter { it.id != id }
}

/** JSON-file list of remembered sources (migrates the v1 "added by IP" set once). */
class SourceStore(private val context: Context) {
    private val file = AtomicFile(File(context.filesDir, "sources.json"))
    private val serializer = ListSerializer(SavedSource.serializer())
    private val _sources = MutableStateFlow<List<SavedSource>>(emptyList())
    val sources: StateFlow<List<SavedSource>> = _sources

    init {
        _sources.value = if (file.baseFile.exists()) {
            runCatching { LocalcastProtocol.json.decodeFromString(serializer, file.readFully().decodeToString()) }
                .getOrDefault(emptyList())
        } else {
            ManualServerStore(context).all().map { SavedSource(host = it.host, port = it.port, manual = true) }
                .also { write(it) }
        }
    }

    @Synchronized
    fun update(fn: (List<SavedSource>) -> List<SavedSource>) {
        val next = fn(_sources.value)
        if (next == _sources.value) return
        _sources.value = next
        write(next)
    }

    fun byName(name: String) = _sources.value.firstOrNull { it.name == name }

    private fun write(list: List<SavedSource>) {
        val out = file.startWrite()
        try {
            out.write(LocalcastProtocol.json.encodeToString(serializer, list).toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            Log.w("LocalcastSources", "write failed", e)
        }
    }
}
