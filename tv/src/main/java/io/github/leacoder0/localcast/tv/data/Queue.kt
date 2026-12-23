package io.github.leacoder0.localcast.tv.data

import io.github.leacoder0.localcast.protocol.VideoEntry

/** One playable entry of a folder queue. */
data class QueueItem(val id: String, val name: String, val size: Long, val durationMs: Long)

fun VideoEntry.toQueueItem() = QueueItem(id, name, size, durationMs)

/**
 * The folder a video was opened from, in play order. Held in memory by the app (not passed through the
 * nav route) so the player never refetches the listing; [lastPlayedId] tells Browse where to put focus back.
 */
class PlaySession(
    val folderKey: String,
    val items: List<QueueItem>,
    /** Server folder id + display name, stored in WatchHistory so Continue watching can rebuild the queue. */
    val folderId: String? = null,
    val folderName: String? = null,
) {
    @Volatile var lastPlayedId: String? = null
}

/**
 * Pure queue / auto-next rules (no Android deps) — covered by unit tests.
 */
object QueueLogic {
    /** Auto-next countdown window before the end. */
    const val UP_NEXT_WINDOW_MS = 10_000L

    /**
     * Natural, case-insensitive name order: "E2" < "E10", "a" == "A".
     * Digit runs compare by numeric value (leading zeros ignored, then shorter run first as a tie-break).
     */
    val naturalOrder: Comparator<String> = Comparator { a, b -> naturalCompare(a, b) }

    fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val si = i; while (i < a.length && a[i].isDigit()) i++
                val sj = j; while (j < b.length && b[j].isDigit()) j++
                val ra = a.substring(si, i).trimStart('0')
                val rb = b.substring(sj, j).trimStart('0')
                if (ra.length != rb.length) return ra.length - rb.length
                val c = ra.compareTo(rb)
                if (c != 0) return c
                val lead = (i - si) - (j - sj)
                if (lead != 0) return lead
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        val rest = (a.length - i) - (b.length - j)
        return if (rest != 0) rest else a.compareTo(b) // stable, deterministic tie-break on case
    }

    /** Play order for a folder: natural name order, regardless of how Browse displays it. */
    fun playOrder(items: List<QueueItem>): List<QueueItem> = items.sortedWith(compareBy(naturalOrder) { it.name })

    /** The item after [currentId], or null at the end / when [currentId] isn't in the queue. */
    fun nextAfter(queue: List<QueueItem>, currentId: String): QueueItem? {
        val i = queue.indexOfFirst { it.id == currentId }
        return if (i < 0) null else queue.getOrNull(i + 1)
    }

    /**
     * Countdown window for a video: the last 10 s, but at most the second half of very short videos
     * so a 6 s clip doesn't show "Up next" from its first frame.
     */
    fun upNextWindowMs(durationMs: Long): Long = minOf(UP_NEXT_WINDOW_MS, durationMs / 2)

    /** Whether the "Up next" card should be visible. */
    fun showUpNext(hasNext: Boolean, dismissed: Boolean, ended: Boolean, positionMs: Long, durationMs: Long): Boolean {
        if (!hasNext || dismissed || ended || durationMs <= 0) return false
        val remaining = durationMs - positionMs
        return remaining <= upNextWindowMs(durationMs)
    }

    /** Seconds shown on the card ("in N s"), never below 0. */
    fun countdownSeconds(positionMs: Long, durationMs: Long): Int =
        ((durationMs - positionMs).coerceAtLeast(0) + 999).div(1000).toInt()

    /** On STATE_ENDED: advance only if there is a next item and the user didn't cancel. */
    fun autoAdvanceOnEnd(hasNext: Boolean, dismissed: Boolean): Boolean = hasNext && !dismissed
}
