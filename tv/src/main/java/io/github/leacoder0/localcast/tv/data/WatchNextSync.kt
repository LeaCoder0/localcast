package io.github.leacoder0.localcast.tv.data

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram

/**
 * Mirrors Continue watching into the launcher's "Watch Next" row (androidx.tvprovider).
 * key -> program id is remembered in prefs so entries are updated in place and deleted when watched/removed.
 * Devices without the TV provider (phone images) just log once and skip.
 */
class WatchNextSync(private val context: Context, private val sources: SourceStore) {
    private val prefs = context.getSharedPreferences("watchnext", Context.MODE_PRIVATE)
    @Volatile private var unavailable = false

    private fun published(): Map<String, Long> = prefs.all.mapNotNull { (k, v) -> (v as? Long)?.let { k to it } }.toMap()

    @SuppressLint("RestrictedApi")
    @Synchronized
    fun sync(entries: Collection<WatchEntry>) {
        if (unavailable) return
        val desired = WatchLogic.continueRow(entries).take(MAX)
        val plan = WatchNextLogic.plan(desired, published())
        val cr = context.contentResolver
        try {
            for ((key, id) in plan.delete) {
                cr.delete(TvContractCompat.buildWatchNextProgramUri(id), null, null)
                prefs.edit { remove(key) }
            }
            for ((id, e) in plan.update) {
                val n = cr.update(TvContractCompat.buildWatchNextProgramUri(id), program(e).toContentValues(), null, null)
                if (n < 1) { // removed by the user from the launcher: publish again
                    prefs.edit { remove(e.key) }
                    insert(e)
                }
            }
            plan.insert.forEach { insert(it) }
            Log.i(TAG, "watch next synced: +${plan.insert.size} ~${plan.update.size} -${plan.delete.size}")
        } catch (e: Exception) {
            unavailable = e is IllegalArgumentException || e is SecurityException || e is NullPointerException
            Log.w(TAG, "watch next sync failed (${if (unavailable) "TV provider unavailable" else "will retry"}): $e")
        }
    }

    private fun insert(e: WatchEntry) {
        val uri = context.contentResolver.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, program(e).toContentValues())
            ?: throw IllegalArgumentException("insert returned null")
        prefs.edit { putLong(e.key, ContentUris.parseId(uri)) }
    }

    @SuppressLint("RestrictedApi")
    private fun program(e: WatchEntry): WatchNextProgram {
        val src = sources.byName(e.server)
        val hp = src?.hp ?: HostPort(e.host, e.port)
        return WatchNextProgram.Builder()
            .setType(TvContractCompat.WatchNextPrograms.TYPE_CLIP)
            .setWatchNextType(
                if (e.upNext) TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
                else TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE,
            )
            .setLastEngagementTimeUtcMillis(e.updatedAt)
            .setTitle(e.name)
            .setDescription(listOfNotNull(e.folderName, e.server).joinToString(" · "))
            .setPosterArtUri(Uri.parse(LocalcastClient.thumbUrl(hp, e.videoId)))
            .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
            .setLastPlaybackPositionMillis(e.positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .setDurationMillis(e.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .setIntentUri(Uri.parse(PlayLink.of(e).copy(host = hp.host, port = hp.port).toUri()))
            .setInternalProviderId(e.key)
            .build()
    }

    private companion object {
        const val TAG = "LocalcastWatchNext"
        const val MAX = 20
    }
}
