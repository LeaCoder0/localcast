package io.github.leacoder0.localcast.tv.data

import java.util.Locale

/** A selectable audio or text track, flattened out of Media3 `Tracks` (pure data, unit-testable). */
data class TrackOption(
    /** Position among the supported tracks of this type (0-based) — the fallback key for track memory. */
    val ordinal: Int,
    val language: String?,
    val label: String?,
    val mimeType: String?,
    val channels: Int = 0,
    val forced: Boolean = false,
    val selected: Boolean = false,
    /** False when this TV has no decoder for it (listed, but can't be picked). */
    val supported: Boolean = true,
    /** A sidecar subtitle file from the server ([label] is then its file name). */
    val external: Boolean = false,
)

/** What the user picked for a folder ("series"): a language plus the ordinal, or subtitles off. */
data class TrackChoice(val language: String?, val ordinal: Int, val off: Boolean = false) {
    fun encode() = if (off) "off" else "${language.orEmpty()}|$ordinal"

    companion object {
        val OFF = TrackChoice(null, -1, off = true)

        fun decode(s: String?): TrackChoice? {
            if (s.isNullOrEmpty()) return null
            if (s == "off") return OFF
            val lang = s.substringBefore('|').ifEmpty { null }
            val ord = s.substringAfter('|', "").toIntOrNull() ?: return null
            return TrackChoice(lang, ord)
        }
    }
}

object TrackLogic {
    private val AUDIO_CODECS = mapOf(
        "audio/mp4a-latm" to "AAC",
        "audio/ac3" to "Dolby Digital",
        "audio/eac3" to "Dolby Digital+",
        "audio/eac3-joc" to "Dolby Atmos",
        "audio/true-hd" to "TrueHD",
        "audio/vnd.dts" to "DTS",
        "audio/vnd.dts.hd" to "DTS-HD",
        "audio/opus" to "Opus",
        "audio/vorbis" to "Vorbis",
        "audio/mpeg" to "MP3",
        "audio/flac" to "FLAC",
        "audio/raw" to "PCM",
    )

    /** "English", "Tamil", … from an ISO 639 code; null for missing/undetermined. */
    fun languageName(code: String?, display: Locale = Locale.ENGLISH): String? {
        if (code.isNullOrBlank() || code.equals("und", true) || code.equals("mul", true)) return null
        val name = Locale.forLanguageTag(code).getDisplayLanguage(display)
        return name.takeIf { it.isNotBlank() && !it.equals(code, true) } ?: code
    }

    fun channelsName(n: Int): String? = when (n) {
        0 -> null
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$n ch"
    }

    fun codecName(mime: String?): String? = mime?.let { AUDIO_CODECS[it] ?: it.substringAfter('/').uppercase() }

    /** Main name: language, else the container's track title, else "Track N". */
    private fun baseName(t: TrackOption, display: Locale): String =
        languageName(t.language, display) ?: usefulTitle(t.label) ?: "Track ${t.ordinal + 1}"

    /** A title that is only a website or bracketed tags says nothing the codec/channels don't. */
    fun usefulTitle(title: String?): String? =
        title?.trim()?.takeIf { it.isNotEmpty() && !it.contains("www.", true) && !it.contains("://") && !it.contains('[') }

    /** e.g. "English · Stereo · AAC". The title is added when it says more than the language ("English (Commentary)"). */
    fun audioLabel(t: TrackOption, display: Locale = Locale.ENGLISH): String {
        val base = baseName(t, display)
        val title = usefulTitle(t.label)?.takeIf { !it.equals(base, true) && languageName(t.language, display) != null }
        return listOfNotNull(if (title != null) "$base ($title)" else base, channelsName(t.channels), codecName(t.mimeType))
            .joinToString(" · ")
    }

    /** e.g. "French · Forced"; a sidecar file: "English · File: Movie.en.srt". */
    fun subtitleLabel(t: TrackOption, display: Locale = Locale.ENGLISH): String =
        if (t.external) {
            listOfNotNull(languageName(t.language, display), if (t.forced) "Forced" else null, "File: ${t.label}").joinToString(" · ")
        } else {
            listOfNotNull(baseName(t, display), if (t.forced) "Forced" else null).joinToString(" · ")
        }

    fun choiceFor(t: TrackOption) = TrackChoice(t.language?.lowercase(), t.ordinal)

    /**
     * Which option to apply for a remembered [choice] in a new file of the same folder.
     * Language wins (preferring the same ordinal if several tracks share it); else the same ordinal if languages are
     * unknown; else null (leave the file's default).
     */
    fun pick(choice: TrackChoice, options: List<TrackOption>): TrackOption? {
        @Suppress("NAME_SHADOWING") val options = options.filter { it.supported }
        if (choice.off || options.isEmpty()) return null
        val lang = choice.language
        if (lang != null) {
            val sameLang = options.filter { it.language.equals(lang, ignoreCase = true) }
            if (sameLang.isNotEmpty()) return sameLang.firstOrNull { it.ordinal == choice.ordinal } ?: sameLang.first()
        }
        // Ordinal fallback only when languages can't be compared (unknown on either side); a file whose tracks
        // are all in *other* known languages keeps its default (e.g. don't switch on Tamil subs for an English choice).
        val cand = options.firstOrNull { it.ordinal == choice.ordinal } ?: return null
        return cand.takeIf { lang == null || languageName(it.language) == null }
    }
}
