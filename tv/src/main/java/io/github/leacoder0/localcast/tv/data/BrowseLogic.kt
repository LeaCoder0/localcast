package io.github.leacoder0.localcast.tv.data

import io.github.leacoder0.localcast.protocol.VideoEntry

/** Browse sort orders (saved). */
enum class SortMode(val label: String) {
    NAME("Name"), DATE("Date (newest)"), SIZE("Size (largest)"), DURATION("Duration (longest)")
}

/** Season/episode parsed from a file name. */
data class Episode(val season: Int?, val episode: Int)

/** A Browse section: a season row, "Episodes", "Other", or the plain video list. */
data class VideoGroup(val title: String?, val videos: List<VideoEntry>)

/** Pure Browse rules — covered by unit tests. */
object BrowseLogic {
    fun sort(videos: List<VideoEntry>, mode: SortMode): List<VideoEntry> = when (mode) {
        SortMode.NAME -> videos.sortedWith(compareBy(QueueLogic.naturalOrder) { it.name })
        SortMode.DATE -> videos.sortedByDescending { it.mtime }
        SortMode.SIZE -> videos.sortedByDescending { it.size }
        SortMode.DURATION -> videos.sortedByDescending { it.durationMs }
    }

    fun hideWatched(videos: List<VideoEntry>, isWatched: (VideoEntry) -> Boolean) = videos.filterNot(isWatched)

    private val SXXEYY = Regex("""(?i)(?<![a-z0-9])s(\d{1,2})[ ._-]?e(\d{1,3})(?!\d)""")
    private val EPISODE = Regex("""(?i)(?<![a-z])(?:episode|ep|e)[ ._-]?(\d{1,3})(?!\d)""")

    /** `S01E03`, `S1E3`, `s01.e03` -> season+episode; `EP03`, `E03`, `Episode 3` -> episode only. */
    fun parseEpisode(name: String): Episode? {
        SXXEYY.find(name)?.let { return Episode(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
        EPISODE.find(name)?.let { return Episode(null, it.groupValues[1].toInt()) }
        return null
    }

    /**
     * Season rows when at least two videos look like episodes: "Season N" (or "Episodes" without a season),
     * each in episode order, then "Other" for the rest (in [otherOrder]). Null = not a series folder.
     */
    fun groupSeries(videos: List<VideoEntry>, otherOrder: (List<VideoEntry>) -> List<VideoEntry> = { it }): List<VideoGroup>? {
        val parsed = videos.map { it to parseEpisode(it.name) }
        val eps = parsed.filter { it.second != null }
        if (eps.size < 2) return null
        val groups = eps.groupBy { it.second!!.season }
            .toSortedMap(compareBy<Int?> { it == null }.thenBy { it ?: 0 })
            .map { (season, list) ->
                VideoGroup(
                    if (season != null) "Season $season" else "Episodes",
                    list.sortedWith(compareBy<Pair<VideoEntry, Episode?>> { it.second!!.episode }
                        .thenBy(QueueLogic.naturalOrder) { it.first.name }).map { it.first },
                )
            }
        val other = parsed.filter { it.second == null }.map { it.first }
        return if (other.isEmpty()) groups else groups + VideoGroup("Other", otherOrder(other))
    }
}
