package club.xiaojiawei.hsscript.controller.javafx

import club.xiaojiawei.hsscript.statistics.GameExecutionTelemetry
import club.xiaojiawei.hsscript.statistics.DailySummary
import java.util.Locale

/** Shared display values for the compact Control and Log pane telemetry. */
data class MainStatisticsSnapshot(
    val totalGameCount: String,
    val playedGameCount: String,
    val winningPercentage: String,
    val gameTime: String,
    val experience: String,
    val experiencePerMinute: String,
) {
    companion object {
        fun from(summary: DailySummary): MainStatisticsSnapshot = from(
            totalGameCount = summary.totalGames,
            playedGameCount = summary.realGames,
            playedWinCount = summary.wins,
            hangingTimeMinutes = summary.playDurationMinutes,
            experience = summary.experience,
            playDurationSeconds = summary.playDurationSeconds,
            timedExperience = summary.timedExperience,
        )

        fun from(
            totalGameCount: Int,
            playedGameCount: Int,
            playedWinCount: Int,
            hangingTimeMinutes: Int,
            experience: Int,
            playDurationSeconds: Long = hangingTimeMinutes.coerceAtLeast(0).toLong() * 60L,
            timedExperience: Int = experience,
        ): MainStatisticsSnapshot = MainStatisticsSnapshot(
            totalGameCount = totalGameCount.toString(),
            playedGameCount = playedGameCount.toString(),
            winningPercentage = if (playedGameCount > 0) {
                String.format(Locale.ROOT, "%.1f%%", playedWinCount.toDouble() / playedGameCount * 100.0)
            } else {
                "?"
            },
            gameTime = formatTime(hangingTimeMinutes),
            experience = experience.toString(),
            experiencePerMinute = GameExecutionTelemetry.experiencePerMinute(timedExperience, playDurationSeconds)
                ?.let { String.format(Locale.ROOT, "%.2f", it) }
                ?: "—",
        )

        private fun formatTime(time: Int): String {
            if (time == 0) return "0"
            if (time < 60) return "${time}m"
            if (time < 1440) {
                return if (time % 60 == 0) "${time / 60}h" else "${time / 60}h${time % 60}m"
            }
            return if (time % 1440 == 0) {
                "${time / 1440}d"
            } else {
                "${time / 1440}d${time % 1440 / 60}h"
            }
        }
    }
}
