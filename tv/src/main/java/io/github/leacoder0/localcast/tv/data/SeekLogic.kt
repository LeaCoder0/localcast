package io.github.leacoder0.localcast.tv.data

/** Pure ±10 s seek rules (no Android deps) — covered by unit tests. */
object SeekLogic {
    const val STEP_MS = 10_000L

    /** Presses closer together than this add up from the previous target. */
    const val ACCUMULATE_WINDOW_MS = 1_500L

    /**
     * Target for a seek of [deltaMs].
     * Quick repeated presses build on the last target ([pendingTargetMs], pressed [sinceLastPressMs] ago),
     * not on the playback position (which may still lag behind while the player buffers/decodes),
     * so three quick presses = 30 s. Result is clamped to [0, duration] (unknown duration -> no upper clamp).
     */
    fun target(
        currentMs: Long,
        pendingTargetMs: Long?,
        sinceLastPressMs: Long,
        deltaMs: Long,
        durationMs: Long,
    ): Long {
        val base = if (pendingTargetMs != null && sinceLastPressMs in 0 until ACCUMULATE_WINDOW_MS) pendingTargetMs else currentMs
        val upper = if (durationMs > 0) durationMs else Long.MAX_VALUE
        return (base + deltaMs).coerceIn(0, upper)
    }
}
