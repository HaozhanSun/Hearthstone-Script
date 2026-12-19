package club.xiaojiawei.hsscript.statistics

import club.xiaojiawei.hsscript.controller.javafx.MainStatisticsSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId

class DailySummaryStoreTest {
    private val pacific = ZoneId.of("America/Los_Angeles")

    @Test
    fun `listener receives the committed summary for immediate UI rendering`() {
        val directory = Files.createTempDirectory("daily-summary-listener")
        try {
            val instant = LocalDate.of(2026, 10, 23).atTime(12, 0).atZone(pacific).toInstant()
            val store = DailySummaryStore(
                directory.resolve("daily-summary.properties"),
                pacific,
                Clock.fixed(instant, pacific),
            )
            var observed: DailySummary? = null
            store.addListener { summary -> observed = summary }

            val committed = store.record(event(id = 111, completedAt = instant, result = true, duration = 3, experience = 18))

            assertEquals(committed, observed)
            assertEquals(
                MainStatisticsSnapshot.from(committed),
                MainStatisticsSnapshot.from(observed!!),
            )
            assertEquals("1", MainStatisticsSnapshot.from(observed!!).totalGameCount)
            assertEquals("100.0%", MainStatisticsSnapshot.from(observed!!).winningPercentage)
            assertEquals("18", MainStatisticsSnapshot.from(observed!!).experience)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `two app sessions on one date aggregate persisted totals`() {
        val directory = Files.createTempDirectory("daily-summary-sessions")
        try {
            val date = LocalDate.of(2026, 10, 23)
            val firstInstant = date.atTime(9, 0).atZone(pacific).toInstant()
            val secondInstant = date.atTime(10, 0).atZone(pacific).toInstant()
            val path = directory.resolve("daily-summary.properties")
            DailySummaryStore(path, pacific, Clock.fixed(secondInstant, pacific)).record(
                event(id = 101, completedAt = firstInstant, result = true, duration = 12, experience = 8),
            )

            val restarted = DailySummaryStore(path, pacific, Clock.fixed(secondInstant, pacific))
            assertEquals(1, restarted.current(date).totalGames)
            assertEquals(1, restarted.current(date).wins)
            restarted.record(
                event(id = 102, completedAt = secondInstant, result = false, duration = 7, experience = 6),
            )

            assertEquals(2, restarted.current(date).totalGames)
            assertEquals(2, restarted.current(date).realGames)
            assertEquals(1, restarted.current(date).wins)
            assertEquals(19, restarted.current(date).playDurationMinutes)
            assertEquals(1_140L, restarted.current(date).playDurationSeconds)
            assertEquals(14, restarted.current(date).experience)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `local midnight rolls over without carrying the prior day`() {
        val directory = Files.createTempDirectory("daily-summary-rollover")
        try {
            val previousDate = LocalDate.of(2026, 10, 23)
            val currentDate = previousDate.plusDays(1)
            val previousInstant = previousDate.atTime(23, 59).atZone(pacific).toInstant()
            val currentInstant = currentDate.atStartOfDay(pacific).toInstant()
            val store = DailySummaryStore(
                directory.resolve("daily-summary.properties"),
                pacific,
                Clock.fixed(currentInstant, pacific),
            )
            store.record(event(id = 201, completedAt = previousInstant, result = true, duration = 4, experience = 3))
            store.record(event(id = 202, completedAt = currentInstant, result = false, duration = 6, experience = 4))

            assertEquals(1, store.current(previousDate).totalGames)
            assertEquals(1, store.current(currentDate).totalGames)
            assertEquals(1, store.current().totalGames)
            assertEquals(6, store.current().playDurationMinutes)
            assertEquals(4, store.current().experience)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `metrics preserve all games and exclude only explicit local surrender from real games`() {
        val directory = Files.createTempDirectory("daily-summary-metrics")
        try {
            val date = LocalDate.of(2026, 10, 23)
            val instant = date.atTime(11, 0).atZone(pacific).toInstant()
            val store = DailySummaryStore(
                directory.resolve("daily-summary.properties"),
                pacific,
                Clock.fixed(instant, pacific),
            )
            store.record(event(id = 301, completedAt = instant, result = true, surrendered = false, duration = 12, experience = 8))
            store.record(event(id = 302, completedAt = instant, result = true, surrendered = true, duration = 3, experience = 4))
            store.record(event(id = 303, completedAt = instant, result = false, surrendered = null, duration = 7, experience = 6))

            val summary = store.current()
            assertEquals(3, summary.totalGames)
            assertEquals(2, summary.realGames)
            assertEquals(1, summary.wins)
            assertEquals(22, summary.playDurationMinutes)
            assertEquals(18, summary.experience)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `startup reconciliation recovers a record committed after the last summary write`() {
        val directory = Files.createTempDirectory("daily-summary-reconcile")
        try {
            val date = LocalDate.of(2026, 10, 23)
            val firstInstant = date.atTime(12, 0).atZone(pacific).toInstant()
            val secondInstant = date.atTime(12, 30).atZone(pacific).toInstant()
            val path = directory.resolve("daily-summary.properties")
            val first = event(id = 401, completedAt = firstInstant, result = true, duration = 5, experience = 2)
            val second = event(id = 402, completedAt = secondInstant, result = false, duration = 8, experience = 4)
            DailySummaryStore(path, pacific, Clock.fixed(secondInstant, pacific)).record(first)

            val restarted = DailySummaryStore(path, pacific, Clock.fixed(secondInstant, pacific))
            restarted.bootstrap(date, listOf(first, second))
            restarted.bootstrap(date, listOf(first, second))

            assertEquals(2, restarted.current(date).totalGames)
            assertEquals(13, restarted.current(date).playDurationMinutes)
            assertEquals(6, restarted.current(date).experience)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `reset clears only today and remains cleared across restart`() {
        val directory = Files.createTempDirectory("daily-summary-reset")
        try {
            val previousDate = LocalDate.of(2026, 10, 22)
            val currentDate = previousDate.plusDays(1)
            val currentInstant = currentDate.atTime(12, 0).atZone(pacific).toInstant()
            val oldToday = event(
                id = 501,
                completedAt = currentDate.atTime(9, 0).atZone(pacific).toInstant(),
                result = true,
                duration = 10,
                experience = 4,
            )
            val previous = event(
                id = 502,
                completedAt = previousDate.atTime(18, 0).atZone(pacific).toInstant(),
                result = false,
                duration = 8,
                experience = 3,
            )
            val path = directory.resolve("daily-summary.properties")
            val store = DailySummaryStore(path, pacific, Clock.fixed(currentInstant, pacific))
            store.record(oldToday)
            store.record(previous)

            store.clear()

            assertEquals(0, store.current(currentDate).totalGames)
            assertEquals(1, store.current(previousDate).totalGames)

            val restarted = DailySummaryStore(path, pacific, Clock.fixed(currentInstant, pacific))
            restarted.bootstrap(currentDate, listOf(oldToday))
            assertEquals(0, restarted.current(currentDate).totalGames)
            assertEquals(1, restarted.current(previousDate).totalGames)

            val newToday = event(
                id = 503,
                completedAt = currentDate.atTime(13, 0).atZone(pacific).toInstant(),
                result = true,
                duration = 6,
                experience = 2,
            )
            restarted.record(newToday)
            assertEquals(1, restarted.current(currentDate).totalGames)
            assertEquals(1, restarted.current(currentDate).wins)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `xp per minute aggregates completed game deltas including wins and losses`() {
        val directory = Files.createTempDirectory("daily-summary-xp-rate")
        try {
            val date = LocalDate.of(2026, 10, 23)
            val instant = date.atTime(11, 0).atZone(pacific).toInstant()
            val store = DailySummaryStore(
                directory.resolve("daily-summary.properties"),
                pacific,
                Clock.fixed(instant, pacific),
            )
            store.record(event(id = 601, completedAt = instant, result = true, duration = 12, experience = 600, durationSeconds = 750L))
            store.record(event(id = 602, completedAt = instant, result = false, duration = 7, experience = 300, durationSeconds = 435L))

            val summary = store.current()
            assertEquals(2, summary.totalGames)
            assertEquals(1_185L, summary.playDurationSeconds)
            assertEquals(900, summary.experience)
            assertEquals(900, summary.timedExperience)
            assertEquals(900.0 * 60.0 / 1_185.0, summary.experiencePerMinute)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `aggregate display keeps sub-minute remainders consistent with exact XP per minute`() {
        val directory = Files.createTempDirectory("daily-summary-subminute-aggregate")
        try {
            val date = LocalDate.of(2026, 10, 23)
            val instant = date.atTime(11, 0).atZone(pacific).toInstant()
            val path = directory.resolve("daily-summary.properties")
            val store = DailySummaryStore(path, pacific, Clock.fixed(instant, pacific))
            val durations = List(14) { 11L * 60L + 22L } + listOf(10L * 60L + 22L, 10L * 60L + 33L)

            durations.forEachIndexed { index, durationSeconds ->
                store.record(
                    event(
                        id = 700 + index,
                        completedAt = instant,
                        result = index % 2 == 0,
                        duration = (durationSeconds / 60L).toInt(),
                        experience = if (index == 0) 866 else 0,
                        durationSeconds = durationSeconds,
                    ),
                )
            }

            val summary = store.current(date)
            assertEquals(10_803L, summary.playDurationSeconds)
            assertEquals(174, durations.sumOf { GameExecutionTelemetry.displayDurationMinutes(it) })
            assertEquals(180, summary.playDurationMinutes)
            assertEquals(866, summary.timedExperience)
            assertEquals(866.0 * 60.0 / 10_803.0, summary.experiencePerMinute!!, 1e-12)

            val displayed = MainStatisticsSnapshot.from(
                totalGameCount = summary.totalGames,
                playedGameCount = summary.realGames,
                playedWinCount = summary.wins,
                hangingTimeMinutes = summary.playDurationMinutes,
                experience = summary.experience,
                playDurationSeconds = summary.playDurationSeconds,
                timedExperience = summary.timedExperience,
            )
            assertEquals("3h", displayed.gameTime)
            assertEquals("4.81", displayed.experiencePerMinute)

            val restarted = DailySummaryStore(path, pacific, Clock.fixed(instant, pacific)).current(date)
            assertEquals(180, restarted.playDurationMinutes)
            assertEquals(10_803L, restarted.playDurationSeconds)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `loading legacy per-game floored aggregate derives display from persisted exact seconds`() {
        val directory = Files.createTempDirectory("daily-summary-normalize-display")
        try {
            val date = LocalDate.of(2026, 10, 23)
            val instant = date.atTime(11, 0).atZone(pacific).toInstant()
            val path = directory.resolve("daily-summary.properties")
            Files.writeString(
                path,
                """
                    schema=3
                    date.$date.totalGames=16
                    date.$date.realGames=16
                    date.$date.wins=8
                    date.$date.playDurationMinutes=174
                    date.$date.playDurationSeconds=10803
                    date.$date.experience=866
                    date.$date.timedExperience=866
                """.trimIndent(),
                StandardCharsets.UTF_8,
            )

            val loaded = DailySummaryStore(path, pacific, Clock.fixed(instant, pacific)).current(date)
            assertEquals(180, loaded.playDurationMinutes)
            assertEquals(10_803L, loaded.playDurationSeconds)
            assertEquals(866.0 * 60.0 / 10_803.0, loaded.experiencePerMinute!!, 1e-12)
            assertTrue(Files.readString(path).contains("date.$date.playDurationMinutes=174"))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `invalid execution interval keeps total XP but is excluded from XP per minute`() {
        val directory = Files.createTempDirectory("daily-summary-xp-rate-invalid")
        try {
            val date = LocalDate.of(2026, 10, 24)
            val instant = date.atTime(11, 0).atZone(pacific).toInstant()
            val store = DailySummaryStore(directory.resolve("daily-summary.properties"), pacific, Clock.fixed(instant, pacific))

            store.record(event(id = 603, completedAt = instant, result = true, duration = 0, experience = 500, durationSeconds = 0L))
            store.record(event(id = 604, completedAt = instant, result = false, duration = 5, experience = 300, durationSeconds = 300L))

            val summary = store.current()
            assertEquals(2, summary.totalGames)
            assertEquals(800, summary.experience)
            assertEquals(300, summary.timedExperience)
            assertEquals(300.0 * 60.0 / 300.0, summary.experiencePerMinute)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `legacy minute summaries migrate to exact seconds without inventing sub-minute precision`() {
        val directory = Files.createTempDirectory("daily-summary-legacy")
        try {
            val date = LocalDate.of(2026, 10, 25)
            val instant = date.atTime(11, 0).atZone(pacific).toInstant()
            val path = directory.resolve("daily-summary.properties")
            Files.writeString(
                path,
                """
                    schema=1
                    date.$date.totalGames=1
                    date.$date.realGames=1
                    date.$date.wins=1
                    date.$date.playDurationMinutes=5
                    date.$date.experience=100
                """.trimIndent(),
                StandardCharsets.UTF_8,
            )

            val summary = DailySummaryStore(path, pacific, Clock.fixed(instant, pacific)).current(date)
            assertEquals(300L, summary.playDurationSeconds)
            assertEquals(100, summary.timedExperience)
            assertEquals(20.0, summary.experiencePerMinute)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun event(
        id: Int,
        completedAt: java.time.Instant,
        result: Boolean,
        surrendered: Boolean? = false,
        duration: Int,
        experience: Int,
        durationSeconds: Long = duration.toLong() * 60L,
    ) = DailyGameSummaryEvent(id, result, surrendered, duration, experience, completedAt, durationSeconds)
}
