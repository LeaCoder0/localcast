package io.github.leacoder0.localcast.tv.data

import io.github.leacoder0.localcast.protocol.Chapter
import kotlin.math.roundToLong

/** Pure player-option rules (no Android deps) — covered by unit tests. */

object Speeds {
    val ALL = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

    /** "1.25×", "2×". */
    fun label(s: Float): String {
        val t = if (s == s.toInt().toFloat()) s.toInt().toString() else s.toString().trimEnd('0')
        return "$t×"
    }
}

/** Fit = letterbox, Fill = stretch to the screen, Zoom = crop to fill. Mapped to PlayerView resize modes in the UI. */
enum class AspectMode(val label: String) { FIT("Fit"), FILL("Fill"), ZOOM("Zoom") }

object ChapterLogic {
    private val INTRO = Regex("""\b(intro|introduction|opening|op)\b""", RegexOption.IGNORE_CASE)

    /** How long the Skip intro button stays up after entering an intro chapter. */
    const val SKIP_WINDOW_MS = 8_000L

    fun isIntro(title: String) = INTRO.containsMatchIn(title)

    /** End of chapter [i]: its own end, else the next chapter's start, else the video's duration. */
    fun endOf(chapters: List<Chapter>, i: Int, durationMs: Long): Long {
        val c = chapters[i]
        if (c.endMs > c.startMs) return c.endMs
        return chapters.getOrNull(i + 1)?.startMs ?: durationMs
    }

    /** Index of the chapter containing [posMs], or -1. */
    fun indexAt(chapters: List<Chapter>, posMs: Long, durationMs: Long): Int =
        chapters.indices.lastOrNull { i -> posMs >= chapters[i].startMs && posMs < endOf(chapters, i, durationMs) } ?: -1

    /** Index of the intro chapter containing [posMs], or -1. */
    fun introAt(chapters: List<Chapter>, posMs: Long, durationMs: Long): Int =
        indexAt(chapters, posMs, durationMs).takeIf { it >= 0 && isIntro(chapters[it].title) } ?: -1

    /** Skip intro is visible from when the intro was entered, for [SKIP_WINDOW_MS], and never past the chapter's end. */
    fun skipVisible(enteredAtMs: Long, posMs: Long, chapterEndMs: Long): Boolean =
        posMs < chapterEndMs && posMs >= enteredAtMs && posMs - enteredAtMs < SKIP_WINDOW_MS
}

object FramePreview {
    /** Debounce before fetching a frame while the user keeps skipping. */
    const val DEBOUNCE_MS = 250L
    const val WIDTH = 320

    /** Round to whole seconds so repeated targets hit Coil's cache. */
    fun roundedT(targetMs: Long): Long = ((targetMs.coerceAtLeast(0)) / 1000.0).roundToLong() * 1000

    fun url(baseUrl: String, id: String, targetMs: Long) =
        "$baseUrl/frame/$id?t=${roundedT(targetMs)}&w=$WIDTH"
}

object ConvertLogic {
    /** Margin of already-converted media needed before resuming mid-stream instead of from 0. */
    const val MARGIN_MS = 5_000L

    /** Start position for the converted (HLS) stream: the old position if the converted part already covers it. */
    fun startAt(wantedMs: Long, availableMs: Long): Long =
        if (wantedMs > 0 && availableMs >= wantedMs + MARGIN_MS) wantedMs else 0
}

enum class SleepMode(val label: String, val minutes: Int) {
    OFF("Off", 0),
    END_OF_VIDEO("End of this video", 0),
    DEBUG_1("1 min (debug)", 1),
    MIN_30("30 min", 30),
    MIN_60("60 min", 60),
    MIN_90("90 min", 90),
    ;

    val timed get() = minutes > 0

    companion object {
        fun choices(debug: Boolean) = entries.filter { debug || it != DEBUG_1 }
    }
}

/** Sleep timer state: [deadlineMs] is wall-clock for timed modes. */
data class SleepTimer(val mode: SleepMode = SleepMode.OFF, val deadlineMs: Long = 0) {
    companion object {
        /** After the timer pauses playback, leave the player if nobody touches the remote for this long. */
        const val EXIT_AFTER_MS = 60_000L

        fun start(mode: SleepMode, nowMs: Long) =
            SleepTimer(mode, if (mode.timed) nowMs + mode.minutes * 60_000L else 0)
    }

    val active get() = mode != SleepMode.OFF

    fun remainingMs(nowMs: Long): Long? = if (mode.timed) (deadlineMs - nowMs).coerceAtLeast(0) else null

    /** Timed modes fire at the deadline; End-of-video fires when the video ends. */
    fun firesNow(nowMs: Long, videoEnded: Boolean): Boolean = when {
        mode.timed -> nowMs >= deadlineMs
        mode == SleepMode.END_OF_VIDEO -> videoEnded
        else -> false
    }

    /** "End of this video" means: don't auto-advance into the next one. */
    val blocksAutoNext get() = mode == SleepMode.END_OF_VIDEO

    /** Exit once [EXIT_AFTER_MS] passed since the later of firing and the last key press. */
    fun shouldExit(firedAtMs: Long, lastInputMs: Long, nowMs: Long): Boolean =
        nowMs - maxOf(firedAtMs, lastInputMs) >= EXIT_AFTER_MS
}
