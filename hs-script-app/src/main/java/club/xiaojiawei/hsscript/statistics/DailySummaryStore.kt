package club.xiaojiawei.hsscript.statistics

import club.xiaojiawei.hsscript.consts.DATA_DIR
import club.xiaojiawei.hsscriptbase.config.log
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList

/** Metrics for all completed games attributed to one local calendar day. */
data class DailySummary(
    val date: LocalDate,
    val totalGames: Int = 0,
    val realGames: Int = 0,
    val wins: Int = 0,
    val playDurationMinutes: Int = 0,
    /** Exact completed-game execution time used for the XP/minute rate. */
    val playDurationSeconds: Long = 0L,
    val experience: Int = 0,
    /** XP from games with a valid Mulligan-to-terminal execution interval. */
    val timedExperience: Int = 0,
    internal val recordIds: Set<Int> = emptySet(),
    internal val resetAt: Instant? = null,
)

val DailySummary.experiencePerMinute: Double?
    get() = GameExecutionTelemetry.experiencePerMinute(timedExperience, playDurationSeconds)

/** A completed game contribution used by the persistent daily summary. */
data class DailyGameSummaryEvent(
    val recordId: Int?,
    val result: Boolean,
    val surrendered: Boolean?,
    val durationMinutes: Int,
    val experience: Int,
    val completedAt: Instant,
    /** Defaults preserve compatibility for callers that only have whole minutes. */
    val durationSeconds: Long = durationMinutes.coerceAtLeast(0).toLong() * 60L,
)

/**
 * Small file-backed store for the metrics shown in the main control/log panes.
 * The file lives below the channel runtime's data directory, so Beta and
 * Stable never share daily totals.
 */
class DailySummaryStore(
    private val path: Path = DATA_DIR.resolve("daily-summary.properties"),
    private val zoneId: ZoneId = PACIFIC_ZONE,
    private val clock: Clock = Clock.system(zoneId),
) {
    private val summaries = linkedMapOf<LocalDate, DailySummary>()
    private val listeners = CopyOnWriteArrayList<(DailySummary) -> Unit>()

    init {
        load()
    }

    fun addListener(listener: (DailySummary) -> Unit) {
        listeners += listener
    }

    @Synchronized
    fun current(): DailySummary = current(LocalDate.now(clock))

    @Synchronized
    fun current(date: LocalDate): DailySummary = summaries[date] ?: DailySummary(date)

    @Synchronized
    fun allSummaries(): List<DailySummary> = summaries.values.toList()

    /**
     * Reset only the selected local day. The SQLite records remain intact, but
     * the reset marker prevents old records from being rehydrated on restart.
     * Games completed after the reset continue to count normally.
     */
    @Synchronized
    fun clear(date: LocalDate = LocalDate.now(clock)): DailySummary {
        val reset = DailySummary(date = date, resetAt = clock.instant())
        summaries[date] = reset
        persist()
        notifyListeners(reset)
        return reset
    }

    /**
     * Reconcile records already present in the authoritative SQLite store.
     * Record ids make this safe to repeat after a crash between DB insertion
     * and summary persistence: missing contributions are added once, while
     * already applied contributions are ignored.
     */
    @Synchronized
    fun bootstrap(date: LocalDate, events: Iterable<DailyGameSummaryEvent>) {
        var summary = summaries[date] ?: DailySummary(date)
        var changed = !summaries.containsKey(date)
        for (event in events) {
            if (event.recordId != null && event.completedAt.atZone(zoneId).toLocalDate().equals(date) &&
                (summary.resetAt == null || event.completedAt.isAfter(summary.resetAt)) &&
                event.recordId !in summary.recordIds
            ) {
                summary = summary.add(event)
                changed = true
            }
        }
        if (changed) {
            summaries[date] = summary
            persist()
        }
    }

    /**
     * Restore a previously snapshotted day (stats reset drill). Only the
     * exact snapshot is written back; records stay intact.
     */
    @Synchronized
    fun restore(summary: DailySummary): DailySummary {
        summaries[summary.date] = summary
        persist()
        notifyListeners(summary)
        return summary
    }

    @Synchronized
    fun record(event: DailyGameSummaryEvent): DailySummary {
        val date = event.completedAt.atZone(zoneId).toLocalDate()
        val current = summaries[date] ?: DailySummary(date)
        if (current.resetAt != null && !event.completedAt.isAfter(current.resetAt)) return current
        if (event.recordId != null && event.recordId in current.recordIds) return current
        val updated = current.add(event)
        summaries[date] = updated
        persist()
        notifyListeners(updated)
        return updated
    }

    private fun DailySummary.add(event: DailyGameSummaryEvent): DailySummary {
        val realGame = event.surrendered != true
        val totalDurationSeconds = playDurationSeconds + event.durationSeconds.coerceAtLeast(0L)
        return copy(
            totalGames = totalGames + 1,
            realGames = realGames + if (realGame) 1 else 0,
            wins = wins + if (realGame && event.result) 1 else 0,
            playDurationMinutes = GameExecutionTelemetry.displayDurationMinutes(totalDurationSeconds),
            playDurationSeconds = totalDurationSeconds,
            experience = experience + event.experience.coerceAtLeast(0),
            timedExperience = timedExperience + if (event.durationSeconds > 0L) event.experience.coerceAtLeast(0) else 0,
            recordIds = if (event.recordId == null) recordIds else recordIds + event.recordId,
        )
    }

    private fun load() {
        if (!Files.isRegularFile(path)) return
        val properties = Properties()
        runCatching {
            Files.newBufferedReader(path, StandardCharsets.UTF_8).use(properties::load)
            val dates = properties.stringPropertyNames()
                .mapNotNull { key ->
                    if (!key.startsWith(DATE_PREFIX) || !key.endsWith(".totalGames")) return@mapNotNull null
                    key.removePrefix(DATE_PREFIX).removeSuffix(".totalGames")
                        .let { runCatching { LocalDate.parse(it) }.getOrNull() }
                }
            for (date in dates) {
                val persistedMinutes = properties.intValue(date, "playDurationMinutes")
                val durationSeconds = properties.longValue(date, "playDurationSeconds")
                    ?: persistedMinutes.toLong() * 60L
                summaries[date] = DailySummary(
                    date = date,
                    totalGames = properties.intValue(date, "totalGames"),
                    realGames = properties.intValue(date, "realGames"),
                    wins = properties.intValue(date, "wins"),
                    playDurationMinutes = GameExecutionTelemetry.displayDurationMinutes(durationSeconds),
                    playDurationSeconds = durationSeconds,
                    experience = properties.intValue(date, "experience"),
                    timedExperience = properties.intValueOrNull(date, "timedExperience")
                        ?: properties.intValue(date, "experience"),
                    recordIds = properties.stringPropertyNames()
                        .firstOrNull { it == "$DATE_PREFIX$date.recordIds" }
                        ?.let { properties.getProperty(it).split(',').mapNotNull(String::toIntOrNull).toSet() }
                        ?: emptySet(),
                    resetAt = properties.getProperty("$DATE_PREFIX$date.resetAt")
                        ?.let { runCatching { Instant.parse(it) }.getOrNull() },
                )
            }
        }.onFailure { error ->
            log.warn(error) { "DAILY_SUMMARY_LOAD_FAILED path=${path.toAbsolutePath()}" }
            summaries.clear()
        }
    }

    private fun Properties.intValue(date: LocalDate, field: String): Int =
        getProperty("$DATE_PREFIX$date.$field")?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    private fun Properties.intValueOrNull(date: LocalDate, field: String): Int? =
        getProperty("$DATE_PREFIX$date.$field")?.toIntOrNull()?.coerceAtLeast(0)

    private fun Properties.longValue(date: LocalDate, field: String): Long? =
        getProperty("$DATE_PREFIX$date.$field")?.toLongOrNull()?.coerceAtLeast(0L)

    private fun persist() {
        runCatching {
            path.parent?.let(Files::createDirectories)
            val temporary = path.resolveSibling("${path.fileName}.tmp-${ProcessHandle.current().pid()}")
            val properties = Properties()
            properties.setProperty("schema", "3")
            summaries.forEach { (date, summary) ->
                properties.setProperty("$DATE_PREFIX$date.totalGames", summary.totalGames.toString())
                properties.setProperty("$DATE_PREFIX$date.realGames", summary.realGames.toString())
                properties.setProperty("$DATE_PREFIX$date.wins", summary.wins.toString())
                properties.setProperty("$DATE_PREFIX$date.playDurationMinutes", summary.playDurationMinutes.toString())
                properties.setProperty("$DATE_PREFIX$date.playDurationSeconds", summary.playDurationSeconds.toString())
                properties.setProperty("$DATE_PREFIX$date.experience", summary.experience.toString())
                properties.setProperty("$DATE_PREFIX$date.timedExperience", summary.timedExperience.toString())
                if (summary.recordIds.isNotEmpty()) {
                    properties.setProperty("$DATE_PREFIX$date.recordIds", summary.recordIds.sorted().joinToString(","))
                }
                summary.resetAt?.let { resetAt ->
                    properties.setProperty("$DATE_PREFIX$date.resetAt", resetAt.toString())
                }
            }
            Files.newBufferedWriter(temporary, StandardCharsets.UTF_8).use { writer ->
                properties.store(writer, "Hearthstone Script daily summaries")
            }
            try {
                Files.move(
                    temporary,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
            }
        }.onFailure { error ->
            log.error(error) { "DAILY_SUMMARY_PERSIST_FAILED path=${path.toAbsolutePath()}" }
        }
    }

    private fun notifyListeners(summary: DailySummary) {
        listeners.forEach { listener ->
            runCatching { listener(summary) }
                .onFailure { error -> log.warn(error) { "DAILY_SUMMARY_LISTENER_FAILED" } }
        }
    }

    companion object {
        val PACIFIC_ZONE: ZoneId = ZoneId.of("America/Los_Angeles")
        private const val DATE_PREFIX = "date."
    }
}

object DailySummaryService {
    private val store = DailySummaryStore()

    fun addListener(listener: (DailySummary) -> Unit) = store.addListener(listener)

    fun current(): DailySummary = store.current()

    fun clearToday(): DailySummary = store.clear().also(DurableTelemetryArchiveService::archiveSummary)

    fun restoreToday(summary: DailySummary): DailySummary =
        store.restore(summary).also(DurableTelemetryArchiveService::archiveSummary)

    fun bootstrap(events: Iterable<DailyGameSummaryEvent>) {
        val byDate = events.groupBy { it.completedAt.atZone(DailySummaryStore.PACIFIC_ZONE).toLocalDate() }
        byDate.forEach { (date, datedEvents) -> store.bootstrap(date, datedEvents) }
        DurableTelemetryArchiveService.archiveSummaries(store.allSummaries())
    }

    fun record(event: DailyGameSummaryEvent): DailySummary = store.record(event)
        .also(DurableTelemetryArchiveService::archiveSummary)

    fun allSummaries(): List<DailySummary> = store.allSummaries()

}
