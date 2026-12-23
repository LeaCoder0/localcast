package io.github.leacoder0.localcast.protocol

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Sidecar subtitle rules shared by the phone server and the TV (the laptop server mirrors [select] and [decode]
 * in `localcast.py`).
 *
 * A subtitle file belongs to `Movie.mkv` when it is
 *  - next to it and named `Movie.srt`, `Movie.en.srt`, `Movie_English.forced.srt`, … (same stem + separator), or
 *  - in a `Subs`/`Subtitles` sub-folder with such a name, or anywhere in `Subs/Movie/` (the usual release layout).
 * When nothing matches, every subtitle file next to the video (and directly in `Subs/`) is offered instead.
 */
object Subtitles {
    val EXTS = setOf("srt", "vtt", "ass", "ssa")

    /** Sub-folder names searched for subtitles (case-insensitive). */
    val SUBDIRS = setOf("subs", "subtitles", "sub")

    /** Cap on how many files a server lists for one video. */
    const val MAX = 20

    fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    fun isSubtitle(name: String) = ext(name) in EXTS
    fun isSubDir(name: String) = name.lowercase() in SUBDIRS
    fun stem(name: String) = if ('.' in name) name.substringBeforeLast('.') else name

    /** Media3 / HTTP mime type of a subtitle format ("srt", "vtt", "ass", "ssa"). */
    fun mimeType(format: String): String = when (format.lowercase()) {
        "vtt" -> "text/vtt"
        "ass", "ssa" -> "text/x-ssa"
        else -> "application/x-subrip"
    }

    /** Same stem as the video, optionally followed by a separator and tags (`Movie.en.srt`, `Movie - English.srt`). */
    fun matches(videoName: String, subName: String): Boolean {
        val v = stem(videoName).lowercase()
        val s = stem(subName).lowercase()
        return s == v || (s.startsWith(v) && s[v.length] in SEPARATORS)
    }

    /**
     * A subtitle file as seen by a server: [dir] is null when it sits next to the video, `"Subs"` when it is directly
     * in a subtitle folder, `"Subs/<name>"` when it is one level deeper.
     */
    data class Candidate<T>(val item: T, val name: String, val dir: String? = null) {
        /** Name shown to the user and sent as [SubtitleEntry.name]. */
        val displayName get() = if (dir == null) name else "$dir/$name"
    }

    /** Which candidates to list for [videoName], with their matched flag: matched ones only, else all, capped. */
    fun <T> select(videoName: String, candidates: List<Candidate<T>>): List<Pair<Candidate<T>, Boolean>> {
        val vStem = stem(videoName).lowercase()
        fun matched(c: Candidate<T>): Boolean {
            val sub = c.dir?.substringAfter('/', "")
            return if (!sub.isNullOrEmpty()) sub.lowercase() == vStem else matches(videoName, c.name)
        }
        val ok = candidates.filter { isSubtitle(it.name) }
        val hits = ok.filter(::matched)
        val chosen = hits.ifEmpty { ok.filter { it.dir == null || '/' !in it.dir } }
        // Exact name (`Movie.srt`) first: that's the one a player should pick by default.
        return chosen.sortedWith(compareBy<Candidate<T>> { !isExact(videoName, it.displayName) }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
            .take(MAX).map { it to hits.isNotEmpty() }
    }

    /** Next to the video with exactly its stem (`Movie.mkv` + `Movie.srt`); [subName] as in [SubtitleEntry.name]. */
    fun isExact(videoName: String, subName: String) = '/' !in subName && stem(subName).equals(stem(videoName), ignoreCase = true)

    /**
     * The sidecar a player shows without being asked: the file named exactly like the video, else a matched one in
     * [deviceLanguage], else a matched one with no language tag, else the first matched one. Forced-only files and
     * unmatched folder files are never picked.
     */
    fun preferred(videoName: String, subs: List<SubtitleEntry>, deviceLanguage: String): SubtitleEntry? {
        val ok = subs.filter { it.matched && !tags(videoName, it.name).forced }
        return ok.firstOrNull { isExact(videoName, it.name) }
            ?: ok.firstOrNull { tags(videoName, it.name).language == deviceLanguage }
            ?: ok.firstOrNull { tags(videoName, it.name).language == null }
            ?: ok.firstOrNull()
    }

    /** What a file name says about a subtitle: ISO 639-1 language (if any), forced, SDH. */
    data class Tags(val language: String?, val forced: Boolean, val sdh: Boolean)

    /**
     * Tags from the part of [subName] after the video's stem (the whole name when it doesn't start with it):
     * `Movie.en.forced.srt` → en/forced, `Subs/2_English.srt` → en, `Movie.pt-BR.srt` → pt.
     */
    fun tags(videoName: String, subName: String): Tags {
        val base = stem(subName.substringAfterLast('/'))
        val vStem = stem(videoName)
        val suffix = base.startsWith(vStem, ignoreCase = true)
        val rest = if (suffix) base.substring(vStem.length) else base
        val tokens = rest.lowercase().replace(REGION, "$1").split(TOKEN_SPLIT).filter { it.isNotEmpty() }
        // Two-letter codes only in a short tag tail (`.en`, `.en.forced`); in a long file name they are mostly tags
        // (`…H.264-FO` is not Faroese), so there only three-letter codes and language names count.
        val short = suffix && tokens.size <= LANG_TOKENS
        val language = tokens.asReversed().take(LANG_TOKENS)
            .firstNotNullOfOrNull { t -> LANGUAGES[t]?.takeIf { short || t.length > 2 } }
        return Tags(language, "forced" in tokens, tokens.any { it == "sdh" || it == "cc" || it == "hi" })
    }

    /**
     * Subtitle bytes as text: BOM-marked UTF-8/UTF-16, else UTF-8 when it decodes cleanly, else Windows-1252
     * (what most old .srt files are in).
     */
    fun decode(bytes: ByteArray): String {
        fun bom(vararg b: Int) = bytes.size >= b.size && b.indices.all { bytes[it] == b[it].toByte() }
        return when {
            bom(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            bom(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            bom(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                String(bytes, Charset.forName("windows-1252"))
            }
        }
    }

    private val SEPARATORS = setOf('.', '_', '-', ' ', '[', '(')
    /** `pt-BR`, `zh-Hans`: keep the language, drop the region/script (else "br" reads as Breton). */
    private val REGION = Regex("\\b([a-z]{2,3})-[a-z]{2,4}\\b")
    private val TOKEN_SPLIT = Regex("[._\\-\\s\\[\\]()0-9]+")
    /** Only the last few tokens can name the language (`Movie.Some.Words.en.forced.srt`). */
    private const val LANG_TOKENS = 3

    /** "en", "eng", "english" → "en"; built from the JVM's ISO 639 tables. */
    private val LANGUAGES: Map<String, String> by lazy {
        val m = HashMap<String, String>()
        for (code in Locale.getISOLanguages()) {
            val l = Locale.forLanguageTag(code)
            m[code] = code
            runCatching { l.isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { m.putIfAbsent(it, code) }
            l.getDisplayLanguage(Locale.ENGLISH).lowercase().takeIf { it.isNotEmpty() && it != code }?.let { m[it] = code }
        }
        // ISO 639-2/B codes common in release names, which the JVM only knows in their /T form.
        mapOf("fre" to "fr", "ger" to "de", "dut" to "nl", "chi" to "zh", "cze" to "cs", "gre" to "el", "per" to "fa",
            "rum" to "ro", "slo" to "sk", "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "geo" to "ka",
            "ice" to "is", "mac" to "mk", "may" to "ms", "wel" to "cy").forEach { (k, v) -> m[k] = v }
        // Two-letter codes that are also everyday words/tags in file names.
        listOf("hi", "it", "no", "to", "is", "as", "an", "or", "so", "be", "my", "me", "am").forEach { m.remove(it) }
        m["hindi"] = "hi"; m["italian"] = "it"; m["norwegian"] = "no"
        m
    }
}
