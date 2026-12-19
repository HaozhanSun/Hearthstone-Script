package club.xiaojiawei.hsscript.status

/**
 * Snapshot of everything ResetStats clears, so a reset drill can restore
 * the original counters exactly. Records in the statistics database are
 * never touched by reset or restore; only the live WarEx counters and
 * today's DailySummary are.
 */
object BetaControlStatsBackup {
    data class Snapshot(
        val warCount: Int,
        val winCount: Int,
        val playedCount: Int,
        val playedWinCount: Int,
        val winStreak: Int,
        val hangingTime: Int,
        val hangingEXP: Int,
        val dailyDate: String,
        val dailyTotalGames: Int,
        val dailyRealGames: Int,
        val dailyWins: Int,
        val dailyPlayDurationMinutes: Int,
        val dailyPlayDurationSeconds: Long,
        val dailyExperience: Int,
        val dailyTimedExperience: Int,
        val dailyRecordIds: List<Int>,
        val dailyResetAt: String,
    )

    /** Returns a rejection reason, or null when [snapshot] is restorable. */
    fun validate(snapshot: Snapshot): String? {
        val counters = listOf(
            snapshot.warCount, snapshot.winCount, snapshot.playedCount,
            snapshot.playedWinCount, snapshot.winStreak, snapshot.hangingTime,
            snapshot.hangingEXP, snapshot.dailyTotalGames, snapshot.dailyRealGames,
            snapshot.dailyWins, snapshot.dailyPlayDurationMinutes,
            snapshot.dailyExperience, snapshot.dailyTimedExperience,
        )
        if (counters.any { it < 0 || it > 10_000_000 }) return "stats-backup-out-of-range"
        if (snapshot.dailyPlayDurationSeconds < 0 ||
            snapshot.dailyPlayDurationSeconds > 10_000_000_000L
        ) {
            return "stats-backup-out-of-range"
        }
        if (snapshot.winCount > snapshot.warCount ||
            snapshot.playedCount > snapshot.warCount ||
            snapshot.playedWinCount > snapshot.playedCount ||
            snapshot.dailyWins > snapshot.dailyRealGames ||
            snapshot.dailyRealGames > snapshot.dailyTotalGames
        ) {
            return "stats-backup-inconsistent"
        }
        if (runCatching { java.time.LocalDate.parse(snapshot.dailyDate) }.isFailure) {
            return "stats-backup-date-invalid"
        }
        if (snapshot.dailyResetAt.isNotEmpty() &&
            runCatching { java.time.Instant.parse(snapshot.dailyResetAt) }.isFailure
        ) {
            return "stats-backup-date-invalid"
        }
        if (snapshot.dailyRecordIds.size > 100_000 ||
            snapshot.dailyRecordIds.any { it < 0 }
        ) {
            return "stats-backup-out-of-range"
        }
        return null
    }
}
