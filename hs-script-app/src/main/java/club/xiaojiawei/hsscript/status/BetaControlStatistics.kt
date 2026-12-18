package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.statistics.Record
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * Pure filter/summary model behind the bridge statistics operations.
 *
 * The filter mirrors the statistics window controls (strategy, played-only,
 * known-surrender-only, exclude-practice) and adds an explicit run-mode and
 * result filter. The summary mirrors the window's summarize pane so bridge
 * numbers and UI numbers describe the same quantities.
 */
object BetaControlStatistics {
    /** Minute-precision local date-time, e.g. 2026-12-18T00:00. */
    val DATE_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

    /** Upper bound on a single summary query window. */
    const val MAX_RANGE_DAYS: Long = 366

    data class Filter(
        val startInclusive: LocalDateTime,
        val endExclusive: LocalDateTime,
        val strategyId: String = "",
        val runMode: String = "",
        val nonSurrenderOnly: Boolean = false,
        val knownSurrenderOnly: Boolean = false,
        val excludePractice: Boolean = false,
        /** "", "true" (wins only) or "false" (losses only). */
        val result: String = "",
    )

    data class StrategySummary(
        val strategyId: String?,
        val strategyName: String?,
        val games: Int,
        val played: Int,
        val playedWins: Int,
    )

    data class Summary(
        val total: Int,
        val wins: Int,
        val losses: Int,
        val played: Int,
        val playedWins: Int,
        val playedWinRatePercent: Double?,
        val surrendered: Int,
        val unknownSurrender: Int,
        val totalExperience: Int,
        val averageExperiencePerGame: Double?,
        val totalDurationSeconds: Long,
        val averageDurationSeconds: Double?,
        val experiencePerMinute: Double?,
        val byRunMode: Map<String, Int>,
        val byStrategy: List<StrategySummary>,
    ) {
        fun toMap(filter: Filter): Map<String, Any?> = linkedMapOf(
            "startInclusive" to filter.startInclusive.format(DATE_TIME_FORMAT),
            "endExclusive" to filter.endExclusive.format(DATE_TIME_FORMAT),
            "strategyId" to filter.strategyId,
            "runMode" to filter.runMode,
            "nonSurrenderOnly" to filter.nonSurrenderOnly,
            "knownSurrenderOnly" to filter.knownSurrenderOnly,
            "excludePractice" to filter.excludePractice,
            "result" to filter.result,
            "total" to total,
            "wins" to wins,
            "losses" to losses,
            "played" to played,
            "playedWins" to playedWins,
            "playedWinRatePercent" to playedWinRatePercent,
            "surrendered" to surrendered,
            "unknownSurrender" to unknownSurrender,
            "totalExperience" to totalExperience,
            "averageExperiencePerGame" to averageExperiencePerGame,
            "totalDurationSeconds" to totalDurationSeconds,
            "averageDurationSeconds" to averageDurationSeconds,
            "experiencePerMinute" to experiencePerMinute,
            "byRunMode" to byRunMode,
            "byStrategy" to byStrategy.map { strategy ->
                linkedMapOf<String, Any?>(
                    "strategyId" to strategy.strategyId,
                    "strategyName" to strategy.strategyName,
                    "games" to strategy.games,
                    "played" to strategy.played,
                    "playedWins" to strategy.playedWins,
                )
            },
        )
    }

    fun parseDateTime(value: String): LocalDateTime? = try {
        LocalDateTime.parse(value, DATE_TIME_FORMAT)
    } catch (_: DateTimeParseException) {
        null
    }

    /** Returns a rejection reason, or null when the filter is acceptable. */
    fun validate(filter: Filter): String? = when {
        !filter.startInclusive.isBefore(filter.endExclusive) -> "statistics-range-invalid"
        Duration.between(filter.startInclusive, filter.endExclusive).toDays() > MAX_RANGE_DAYS ->
            "statistics-range-too-large"
        filter.runMode.isNotEmpty() && RunModeEnum.entries.none { it.name == filter.runMode } ->
            "statistics-run-mode-invalid"
        filter.result !in setOf("", "true", "false") -> "statistics-result-invalid"
        filter.strategyId.length > 128 -> "statistics-strategy-invalid"
        else -> null
    }

    fun filter(records: List<Record>, filter: Filter): List<Record> = records.filter { record ->
        (filter.strategyId.isEmpty() || record.strategyId == filter.strategyId) &&
            (filter.runMode.isEmpty() || record.runMode?.name == filter.runMode) &&
            (!filter.nonSurrenderOnly || record.surrendered == false) &&
            (!filter.knownSurrenderOnly || record.surrendered != null) &&
            (!filter.excludePractice || record.runMode != RunModeEnum.PRACTICE) &&
            (filter.result.isEmpty() || record.result == filter.result.toBooleanStrict())
    }

    fun summarize(records: List<Record>): Summary {
        val durations = records.mapNotNull { record ->
            val start = record.startTime ?: return@mapNotNull null
            val end = record.endTime ?: return@mapNotNull null
            Duration.between(start, end).seconds.takeIf { it >= 0 }
        }
        val totalSeconds = durations.sum()
        val playedRecords = records.filter { it.surrendered == false }
        val playedWins = playedRecords.count { it.result == true }
        val totalExperience = records.sumOf { it.experience ?: 0 }
        return Summary(
            total = records.size,
            wins = records.count { it.result == true },
            losses = records.count { it.result == false },
            played = playedRecords.size,
            playedWins = playedWins,
            playedWinRatePercent = if (playedRecords.isEmpty()) {
                null
            } else {
                playedWins * 100.0 / playedRecords.size
            },
            surrendered = records.count { it.surrendered == true },
            unknownSurrender = records.count { it.surrendered == null },
            totalExperience = totalExperience,
            averageExperiencePerGame = if (records.isEmpty()) {
                null
            } else {
                totalExperience.toDouble() / records.size
            },
            totalDurationSeconds = totalSeconds,
            averageDurationSeconds = if (durations.isEmpty()) {
                null
            } else {
                totalSeconds.toDouble() / durations.size
            },
            experiencePerMinute = if (totalSeconds > 0) {
                totalExperience * 60.0 / totalSeconds
            } else {
                null
            },
            byRunMode = records.groupingBy { it.runMode?.name ?: "UNKNOWN" }.eachCount(),
            byStrategy = records.groupBy { it.strategyId }
                .map { (strategyId, games) ->
                    val played = games.filter { it.surrendered == false }
                    StrategySummary(
                        strategyId = strategyId,
                        strategyName = games.firstOrNull()?.strategyName,
                        games = games.size,
                        played = played.size,
                        playedWins = played.count { it.result == true },
                    )
                }
                .sortedByDescending { it.games },
        )
    }
}
