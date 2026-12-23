package io.github.leacoder0.localcast.tv.data

import kotlinx.coroutines.delay
import java.io.IOException

/**
 * "Wake tolerance": a phone source freezes its server while the screen is off and needs a few seconds.
 * Requests retry quietly with short connect timeouts and growing pauses for up to [BUDGET_MS].
 */
object WakeRetry {
    const val BUDGET_MS = 25_000L
    private val DELAYS = longArrayOf(1_000, 2_000, 3_000, 4_000, 5_000)

    /** Pause before retry number [attempt] (0-based): 1, 2, 3, 4, then 5 s. */
    fun delayFor(attempt: Int): Long = DELAYS[attempt.coerceIn(0, DELAYS.size - 1)]

    /** Retry only if the pause still fits in the budget. */
    fun shouldRetry(elapsedMs: Long, nextDelayMs: Long): Boolean = elapsedMs + nextDelayMs <= BUDGET_MS

    /** The whole schedule (for tests/docs): pauses until the budget runs out, assuming instant failures. */
    fun schedule(): List<Long> {
        val out = ArrayList<Long>()
        var elapsed = 0L
        var i = 0
        while (true) {
            val d = delayFor(i)
            if (!shouldRetry(elapsed, d)) return out
            out += d; elapsed += d; i++
        }
    }
}

/** Not worth retrying: the server answered, just not with what we wanted. */
class HttpStatusException(val code: Int, url: String) : IOException("HTTP $code from $url")

/**
 * Run [block], retrying network failures per [WakeRetry]. [onWaking] gets true after the first failure
 * (UI shows "Waking <name>…") and false when done either way.
 */
suspend fun <T> withWake(
    onWaking: (Boolean) -> Unit = {},
    clock: () -> Long = System::currentTimeMillis,
    block: suspend () -> T,
): T {
    val start = clock()
    var attempt = 0
    try {
        while (true) {
            try {
                return block()
            } catch (e: HttpStatusException) {
                throw e
            } catch (e: IOException) {
                val d = WakeRetry.delayFor(attempt)
                if (!WakeRetry.shouldRetry(clock() - start, d)) throw e
                if (attempt == 0) onWaking(true)
                delay(d)
                attempt++
            }
        }
    } finally {
        if (attempt > 0) onWaking(false)
    }
}
