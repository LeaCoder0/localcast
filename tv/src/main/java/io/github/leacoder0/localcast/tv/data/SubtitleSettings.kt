package io.github.leacoder0.localcast.tv.data

import android.content.Context
import androidx.core.content.edit
import java.util.Locale
import kotlin.math.abs

/** Subtitle text size, as a multiple of Media3's default (5.33% of the video height). */
enum class SubSize(val label: String, val scale: Float) {
    SMALL("Small", 0.8f), NORMAL("Normal", 1f), LARGE("Large", 1.3f), HUGE("Huge", 1.65f)
}

/** Text colour (ARGB). */
enum class SubColor(val label: String, val argb: Int) {
    WHITE("White", 0xFFFFFFFF.toInt()), YELLOW("Yellow", 0xFFFFE135.toInt()), CYAN("Cyan", 0xFF7FE8FF.toInt()),
    GREEN("Green", 0xFF9CFF8A.toInt()),
}

/** What sits behind the text: an outline only, or a black box of some opacity. */
enum class SubBackground(val label: String, val boxAlpha: Int) {
    OUTLINE("Outline", 0), BOX_50("Box 50%", 128), BOX_75("Box 75%", 192), SOLID("Solid", 255)
}

/** Distance of the bottom line from the bottom of the video, as a fraction of its height. */
enum class SubPosition(val label: String, val bottomFraction: Float) {
    BOTTOM("Bottom", 0.08f), RAISED("Raised", 0.16f), HIGH("High", 0.26f)
}

data class SubtitleStyle(
    val size: SubSize = SubSize.NORMAL,
    val color: SubColor = SubColor.WHITE,
    val background: SubBackground = SubBackground.OUTLINE,
    val position: SubPosition = SubPosition.BOTTOM,
)

object SubtitleDelay {
    /** The sync buttons: −1 s, −0.1 s, +0.1 s, +1 s. */
    val STEPS = listOf(-1000L, -100L, 100L, 1000L)
    const val MAX_MS = 60_000L

    fun adjust(current: Long, step: Long) = (current + step).coerceIn(-MAX_MS, MAX_MS)

    /** "0.0 s", "+0.3 s", "−1.2 s" (positive = subtitles appear later). */
    fun label(ms: Long): String {
        val s = String.format(Locale.US, "%.1f s", abs(ms) / 1000.0)
        return when { ms > 0 -> "+$s"; ms < 0 -> "−$s"; else -> s }
    }

    fun stepLabel(step: Long): String =
        (if (step < 0) "−" else "+") + if (abs(step) >= 1000) "${abs(step) / 1000} s" else "0.${abs(step) / 100} s"
}

/** Subtitle look (global) and sync offset (per video), saved on the TV. */
class SubtitlePrefs(context: Context) {
    private val prefs = context.getSharedPreferences("subtitles", Context.MODE_PRIVATE)

    var style: SubtitleStyle
        get() = SubtitleStyle(
            size = enumOr(prefs.getString("size", null), SubSize.NORMAL),
            color = enumOr(prefs.getString("color", null), SubColor.WHITE),
            background = enumOr(prefs.getString("background", null), SubBackground.OUTLINE),
            position = enumOr(prefs.getString("position", null), SubPosition.BOTTOM),
        )
        set(v) = prefs.edit {
            putString("size", v.size.name)
            putString("color", v.color.name)
            putString("background", v.background.name)
            putString("position", v.position.name)
        }

    /** Sync offset for one video ([videoKey] = the resume key, so it follows the file). */
    fun delay(videoKey: String): Long = prefs.getLong("delay|$videoKey", 0)

    fun setDelay(videoKey: String, ms: Long) = prefs.edit {
        if (ms == 0L) remove("delay|$videoKey") else putLong("delay|$videoKey", ms)
    }

    private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
        enumValues<E>().firstOrNull { it.name == name } ?: default
}
