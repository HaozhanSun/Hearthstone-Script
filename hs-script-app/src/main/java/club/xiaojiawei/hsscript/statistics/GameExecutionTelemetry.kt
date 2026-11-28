package club.xiaojiawei.hsscript.statistics

import java.time.Duration
import java.time.LocalDateTime

/**
 * Timing and rate semantics for one completed game.
 *
 * The execution interval starts when the game enters the Mulligan/start
 * lifecycle (`WarEx.startWar`) and ends at the authoritative terminal result
 * (`WarEx.endWar`). Queue wait, deck selection, reward animation, and
 * post-game navigation are outside this interval because they are not part of
 * the stored start/end timestamps.
 */
object GameExecutionTelemetry {
    fun executionDurationSeconds(mulliganStartMillis: Long, terminalEndMillis: Long): Long? {
        if (mulliganStartMillis <= 0L || terminalEndMillis <= 0L || terminalEndMillis < mulliganStartMillis) return null
        return (terminalEndMillis - mulliganStartMillis) / 1000L
    }

    fun executionDurationSeconds(start: LocalDateTime?, end: LocalDateTime?): Long? {
        if (start == null || end == null) return null
        return Duration.between(start, end).seconds.takeIf { it >= 0L }
    }

    /** Existing compact telemetry displays whole elapsed minutes, rounded down. */
    fun displayDurationMinutes(durationSeconds: Long?): Int =
        ((durationSeconds ?: 0L).coerceAtLeast(0L) / 60L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** XP per minute is calculated from completed-game deltas, never app uptime. */
    fun experiencePerMinute(experience: Int, durationSeconds: Long?): Double? {
        val seconds = durationSeconds?.takeIf { it > 0L } ?: return null
        return experience.coerceAtLeast(0).toDouble() * 60.0 / seconds.toDouble()
    }
}
