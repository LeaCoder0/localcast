package io.github.leacoder0.localcast.tv.data

import android.content.Context
import androidx.core.content.edit

/** v1 "added by IP" set; only read once to migrate into [SourceStore]. */
class ManualServerStore(context: Context) {
    private val prefs = context.getSharedPreferences("servers", Context.MODE_PRIVATE)

    fun all(): List<HostPort> =
        prefs.getStringSet(KEY, emptySet()).orEmpty().mapNotNull { parseHostPort(it) }.sortedBy { it.key }

    fun add(hp: HostPort) = prefs.edit { putStringSet(KEY, prefs.getStringSet(KEY, emptySet()).orEmpty() + hp.key) }

    fun remove(hp: HostPort) = prefs.edit { putStringSet(KEY, prefs.getStringSet(KEY, emptySet()).orEmpty() - hp.key) }

    private companion object { const val KEY = "manual" }
}

/** Audio/subtitle choice per folder ("series"); applied when the next video of that folder opens. */
class TrackMemoryStore(context: Context) {
    private val prefs = context.getSharedPreferences("tracks", Context.MODE_PRIVATE)

    fun get(folderKey: String, kind: String): TrackChoice? = TrackChoice.decode(prefs.getString("$folderKey|$kind", null))

    fun put(folderKey: String, kind: String, choice: TrackChoice) = prefs.edit { putString("$folderKey|$kind", choice.encode()) }

    companion object {
        const val AUDIO = "audio"
        const val TEXT = "text"
    }
}

/** Browse sort/filter choices (global, saved). */
class BrowsePrefs(context: Context) {
    private val prefs = context.getSharedPreferences("browse", Context.MODE_PRIVATE)

    var sort: SortMode
        get() = runCatching { SortMode.valueOf(prefs.getString("sort", null) ?: "") }.getOrDefault(SortMode.DATE)
        set(v) = prefs.edit { putString("sort", v.name) }

    var hideWatched: Boolean
        get() = prefs.getBoolean("hideWatched", false)
        set(v) = prefs.edit { putBoolean("hideWatched", v) }
}
