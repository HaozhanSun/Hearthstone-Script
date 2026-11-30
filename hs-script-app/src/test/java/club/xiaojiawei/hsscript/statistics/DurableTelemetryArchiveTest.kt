package club.xiaojiawei.hsscript.statistics

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DurableTelemetryArchiveTest {
    private val zone = DailySummaryStore.PACIFIC_ZONE

    @Test
    fun `archive path is outside the versioned runtime and has a non-windows fallback`() {
        val runtime = java.nio.file.Path.of("C:/Program Files/Hearthstone Script")
        val archive = TelemetryArchivePath.resolve("C:/Users/test/AppData/Local", "C:/Users/test")
        val fallback = TelemetryArchivePath.resolve(null, "/home/test")

        assertFalse(archive.startsWith(runtime))
        assertEquals(java.nio.file.Path.of("C:/Users/test/AppData/Local/Hearthstone Script/telemetry-archive"), archive)
        assertEquals(java.nio.file.Path.of("/home/test/.local/share/Hearthstone Script/telemetry-archive"), fallback)
    }

    @Test
    fun `SQLite backfill and live contributions are idempotent and contain only requested telemetry`() {
        val directory = Files.createTempDirectory("telemetry-archive-games")
        try {
            val dao = RecordDao(directory.resolve("statistics.db").toString())
            val date = LocalDate.of(2024, 2, 29)
            // RecordDao stores LocalDateTime at +08:00; this time maps to the
            // same calendar date in Pacific time after the timezone conversion.
            val start = date.atTime(21, 0)
            val winner = dao.insert(record("strategy-1", "Pirate DH", true, false, 100, start, start.plusMinutes(10)))
            val concession = dao.insert(record("strategy-1", "Pirate DH", false, true, 50, start.plusHours(1), start.plusHours(1).plusMinutes(1)))
            val archive = DurableTelemetryArchive(directory.resolve("outbox"), "beta", Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneId.of("UTC")))

            assertEquals(2, archive.archiveRecords(dao.findAll()))
            assertFalse(archive.archiveRecord(winner))
            assertFalse(archive.archiveRecord(concession))
            dao.update(winner.copy(experience = 999))
            val correctedAfterRestart = RecordDao(directory.resolve("statistics.db").toString()).findById(winner.id!!)!!
            assertEquals(winner.telemetryId, correctedAfterRestart.telemetryId, "row corrections must retain the telemetry identity across DAO restart")
            val restartedArchive = DurableTelemetryArchive(directory.resolve("outbox"), "beta")
            assertTrue(restartedArchive.archiveRecord(correctedAfterRestart), "changed data appends a correction revision")
            assertFalse(DurableTelemetryArchive(directory.resolve("outbox"), "beta").archiveRecord(correctedAfterRestart), "replay after restart must not append the correction twice")
            assertEquals(0, archive.archiveRecords(dao.findAll()), "replay must stay idempotent")
            assertEquals(2, restartedArchive.readAllContributions().size, "a correction must not be double-counted")
            assertEquals(3, restartedArchive.readAllContributionRevisions().size, "the original and correction remain immutable")

            val aggregate = restartedArchive.aggregate()
            assertEquals(2, aggregate.totalGames)
            assertEquals(1, aggregate.nonSurrenderGames)
            assertEquals(1, aggregate.wins)
            assertEquals(660L, aggregate.totalGameSeconds)
            assertEquals(1_049L, aggregate.experience)
            assertEquals(1_049.0 * 60 / 660, aggregate.experiencePerMinute!!, 0.0001)
            assertTrue(archive.readAllContributions().all {
                it.date == date.toString() && it.strategy == "Pirate DH" && it.sourceRecordId != null
            })
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `clear today appends a new summary epoch without deleting per game history`() {
        val directory = Files.createTempDirectory("telemetry-archive-reset")
        try {
            val date = LocalDate.of(2026, 11, 29)
            val instant = date.atTime(12, 0).atZone(zone).toInstant()
            val summaries = DailySummaryStore(directory.resolve("daily-summary.properties"), zone, Clock.fixed(instant, zone))
            val archive = DurableTelemetryArchive(directory.resolve("outbox"), "beta", Clock.fixed(instant, zone))
            val dao = RecordDao(directory.resolve("statistics.db").toString())
            val firstStart = date.atTime(8, 0)
            val first = dao.insert(record("s", "Test Strategy", true, false, 40, firstStart, firstStart.plusMinutes(5)))
            archive.archiveRecord(first)
            archive.archiveSummary(summaries.record(event(first.id, date, instant, true, 5, 40)))

            val reset = summaries.clear(date)
            archive.archiveSummary(reset)
            val second = dao.insert(record("s", "Test Strategy", false, false, 20, firstStart.plusHours(1), firstStart.plusHours(1).plusMinutes(5)))
            archive.archiveRecord(second)
            archive.archiveSummary(summaries.record(event(second.id, date, instant.plusSeconds(1), false, 5, 20)))
            assertEquals(0, archive.archiveRecords(dao.findAll()), "restart backfill must not duplicate pre/post-clear games")

            val reopened = DurableTelemetryArchive(directory.resolve("outbox"), "beta", Clock.fixed(instant, zone))
            assertEquals(2, reopened.readAllContributions().size)
            assertEquals(2L, reopened.aggregate().totalGames)
            assertEquals(1L, reopened.aggregate().wins)
            assertTrue(reopened.readAllSnapshots().any { it.resetAt != null })
            assertEquals(3, reopened.readAllSnapshots().size, "pre-clear, clear marker and post-clear summary remain in outbox")
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `calendar two year cutoff is inclusive and archive has no age pruning`() {
        val directory = Files.createTempDirectory("telemetry-archive-retention")
        try {
            val today = LocalDate.of(2028, 2, 29)
            val cutoff = TelemetryArchiveRetentionPolicy.cutoffDate(today)
            assertEquals(LocalDate.of(2026, 2, 28), cutoff)
            assertTrue(TelemetryArchiveRetentionPolicy.isInsideMinimumRetention(cutoff, today))
            assertFalse(TelemetryArchiveRetentionPolicy.isInsideMinimumRetention(cutoff.minusDays(1), today))

            val archive = DurableTelemetryArchive(directory, "stable", Clock.fixed(Instant.parse("2028-02-29T12:00:00Z"), ZoneId.of("UTC")))
            archive.archiveSummary(DailySummary(cutoff, totalGames = 3, realGames = 3, wins = 2))
            archive.archiveSummary(DailySummary(cutoff.minusDays(1), totalGames = 4, realGames = 4, wins = 1))
            archive.archiveSummary(DailySummary(cutoff, totalGames = 3, realGames = 3, wins = 2))

            val afterRestart = DurableTelemetryArchive(directory, "stable")
            assertEquals(2, afterRestart.readAllSnapshots().size)
            assertEquals(setOf(cutoff.toString(), cutoff.minusDays(1).toString()), afterRestart.readAllSnapshots().map { it.date }.toSet())
            assertEquals(0, Files.walk(directory).use { paths -> paths.filter { it.fileName.toString().contains("tmp-") }.count() })
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `identical daily snapshot metrics are idempotent after restart with a later observation time`() {
        val directory = Files.createTempDirectory("telemetry-archive-snapshot-replay")
        try {
            val summary = DailySummary(LocalDate.of(2026, 11, 30), totalGames = 4, realGames = 3, wins = 2, experience = 120)
            val firstTime = Instant.parse("2026-11-30T18:00:00Z")
            val replayTime = firstTime.plusSeconds(600)
            val firstWriter = DurableTelemetryArchive(directory, "stable", Clock.fixed(firstTime, ZoneId.of("UTC")))
            val restartedWriter = DurableTelemetryArchive(directory, "stable", Clock.fixed(replayTime, ZoneId.of("UTC")))

            assertTrue(firstWriter.archiveSummary(summary))
            assertFalse(restartedWriter.archiveSummary(summary), "observation timestamp alone must not create a conflicting revision")
            val snapshots = restartedWriter.readAllSnapshots()
            assertEquals(1, snapshots.size)
            assertEquals(firstTime.toString(), snapshots.single().snapshotAt, "the first immutable observation remains authoritative")
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `database completion dates are converted from stored plus eight offset to pacific day`() {
        val directory = Files.createTempDirectory("telemetry-archive-date-boundary")
        try {
            val dao = RecordDao(directory.resolve("statistics.db").toString())
            // The stored LocalDateTime is interpreted at +08:00 by RecordDao;
            // 02:00 there is 10:00 the previous day in Pacific time.
            val row = dao.insert(record(
                "strategy", "Boundary Strategy", true, false, 7,
                LocalDateTime.of(2026, 11, 30, 1, 0),
                LocalDateTime.of(2026, 11, 30, 2, 0),
            ))
            val archive = DurableTelemetryArchive(directory.resolve("outbox"), "stable")

            assertTrue(archive.archiveRecord(row))
            assertEquals("2026-11-29", archive.readAllContributions().single().date)
            assertEquals(3_600L, archive.aggregate().totalGameSeconds)

            val pacificCompletedAt = row.endTime!!.toPacificInstantFromStoredRecord()
            val summaries = DailySummaryStore(directory.resolve("daily-summary.properties"), zone)
            summaries.bootstrap(
                LocalDate.of(2026, 11, 29),
                listOf(event(row.id, LocalDate.of(2026, 11, 29), pacificCompletedAt, true, 60, 7)),
            )
            assertEquals(1, summaries.current(LocalDate.of(2026, 11, 29)).totalGames)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `recreated sqlite database can reuse row ids without colliding with archived games`() {
        val directory = Files.createTempDirectory("telemetry-archive-db-reset")
        try {
            val database = directory.resolve("statistics.db")
            val archive = DurableTelemetryArchive(directory.resolve("outbox"), "beta")
            val start = LocalDate.of(2026, 11, 29).atTime(21, 0)
            val firstDao = RecordDao(database.toString())
            val first = firstDao.insert(record("strategy", "Reset fixture", true, false, 10, start, start.plusMinutes(1)))
            assertEquals(1, first.id)
            assertTrue(archive.archiveRecord(first))

            Files.deleteIfExists(database)
            Files.deleteIfExists(database.resolveSibling("statistics.db-journal"))
            Files.deleteIfExists(database.resolveSibling("statistics.db-wal"))
            Files.deleteIfExists(database.resolveSibling("statistics.db-shm"))

            val recreatedDao = RecordDao(database.toString())
            val recreated = recreatedDao.insert(record("strategy", "Reset fixture", false, false, 20, start.plusHours(1), start.plusHours(1).plusMinutes(1)))
            assertEquals(first.id, recreated.id, "SQLite AUTOINCREMENT starts over after the database file is recreated")
            assertNotEquals(first.telemetryId, recreated.telemetryId)
            assertTrue(archive.archiveRecord(recreated))
            assertEquals(2, archive.readAllContributions().size)
            assertEquals(2, archive.aggregate().totalGames)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `remote outbox sync is create only private main retryable and idempotent`() {
        val directory = Files.createTempDirectory("telemetry-archive-sync")
        try {
            val archive = DurableTelemetryArchive(directory, "beta")
            archive.archiveSummary(DailySummary(LocalDate.of(2026, 11, 30), totalGames = 2, realGames = 2, wins = 1))
            val remote = FakeRemote()
            val sync = TelemetryArchiveOutboxSync(directory, client = remote)

            remote.failAfterCommitOnce = true
            assertThrows(TelemetryArchiveSyncException::class.java) { sync.syncPending() }
            assertTrue(Files.exists(directory.resolve("snapshots")), "local outbox remains source of truth after remote failure")
            assertEquals(0, sync.syncPending(), "retry sees the identical remote file and records local acknowledgement")
            assertEquals(1, remote.committedFiles)
            assertEquals(0, sync.syncPending(), "subsequent retry is served from the local sync index")
            assertTrue(remote.files.keys.single().startsWith("telemetry-archive/snapshots/"))
            assertFalse(remote.operations.any { it.contains("DELETE") || it.contains("force=true") })

            archive.archiveSummary(DailySummary(LocalDate.of(2026, 12, 1), totalGames = 1))
            remote.metadata = TelemetryArchiveRepository(isPrivate = false, defaultBranch = "main")
            assertThrows(TelemetryArchiveSyncException::class.java) { sync.syncPending() }
            remote.metadata = TelemetryArchiveRepository(isPrivate = true, defaultBranch = "develop")
            assertThrows(TelemetryArchiveSyncException::class.java) { sync.syncPending() }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `sync refuses overwrite when a remote path contains different bytes`() {
        val directory = Files.createTempDirectory("telemetry-archive-collision")
        try {
            val archive = DurableTelemetryArchive(directory, "beta")
            archive.archiveSummary(DailySummary(LocalDate.of(2026, 11, 30), totalGames = 2))
            val remote = FakeRemote()
            val file = Files.walk(directory).use { it.filter { path -> path.fileName.toString().endsWith(".json") }.findFirst().orElseThrow() }
            val rel = directory.relativize(file).joinToString("/") { it.toString() }
            remote.files["telemetry-archive/$rel"] = "different".toByteArray()

            assertThrows(TelemetryArchiveSyncException::class.java) { TelemetryArchiveOutboxSync(directory, client = remote).syncPending() }
            assertEquals("different", String(remote.files.values.single()))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `stale local acknowledgement cannot hide a missing remote file`() {
        val directory = Files.createTempDirectory("telemetry-archive-stale-ack")
        try {
            val bytes = "{\"game\":1}\n".toByteArray()
            Files.write(directory.resolve("game.json"), bytes)
            val localAck = java.util.Properties().apply {
                setProperty("game.json", java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
            }
            Files.newBufferedWriter(directory.resolve(".remote-sync.properties")).use { localAck.store(it, "test cache") }
            val remote = FakeRemote()

            assertEquals(1, TelemetryArchiveOutboxSync(directory, client = remote).syncPending())
            assertEquals(bytes.toList(), remote.files.getValue("telemetry-archive/game.json").toList())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `large backlog uploads all game and snapshot files in bounded resumable commits`() {
        val directory = Files.createTempDirectory("telemetry-archive-batch-scale")
        try {
            val games = directory.resolve("games/beta")
            val snapshots = directory.resolve("snapshots/beta")
            Files.createDirectories(games)
            Files.createDirectories(snapshots)
            repeat(3_869) { index -> Files.writeString(games.resolve("game-$index.json"), "{\"n\":$index}\n") }
            repeat(77) { index -> Files.writeString(snapshots.resolve("day-$index.json"), "{\"day\":$index}\n") }

            val remote = FakeRemote()
            val progress = mutableListOf<String>()
            val sync = TelemetryArchiveOutboxSync(directory, client = remote, progress = progress::add)

            assertEquals(3_946, sync.syncPending())
            assertEquals(3_946, remote.files.size)
            assertEquals(20, remote.batchCount, "200 files per Git Data commit keeps a 3,946-file backlog to a small number of commits")
            assertTrue(remote.files.keys.count { it.contains("/games/") } == 3_869)
            assertTrue(remote.files.keys.count { it.contains("/snapshots/") } == 77)
            assertTrue(progress.any { it.contains("phase=batch-committed") && it.contains("committed=3946") })
            assertEquals(0, sync.syncPending(), "restart reconciliation should verify all remote blobs without uploading again")
            assertEquals(20, remote.batchCount)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `concurrent ref advance retries from fresh tree without overwriting matching paths`() {
        val directory = Files.createTempDirectory("telemetry-archive-ref-race")
        try {
            Files.writeString(directory.resolve("game.json"), "{\"game\":1}\n")
            val remote = FakeRemote().apply { raceNextBatch = true }
            val sync = TelemetryArchiveOutboxSync(directory, client = remote)

            assertEquals(1, sync.syncPending())
            assertEquals(1, remote.files.size)
            assertTrue(remote.operations.any { it.startsWith("RACE") })
            assertEquals(0, sync.syncPending())
            assertEquals(1, remote.files.size)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun record(
        strategyId: String,
        strategyName: String,
        result: Boolean,
        surrendered: Boolean?,
        experience: Int,
        start: LocalDateTime,
        end: LocalDateTime,
    ) = Record(
        strategyId = strategyId,
        strategyName = strategyName,
        runMode = RunModeEnum.CASUAL,
        result = result,
        surrendered = surrendered,
        experience = experience,
        startTime = start,
        endTime = end,
    )

    private fun event(id: Int?, date: LocalDate, completedAt: Instant, result: Boolean, minutes: Int, experience: Int) =
        DailyGameSummaryEvent(id, result, false, minutes, experience, completedAt, minutes * 60L)

    private class FakeRemote : TelemetryArchiveRemoteClient {
        var metadata = TelemetryArchiveRepository(isPrivate = true, defaultBranch = "main")
        val files = linkedMapOf<String, ByteArray>()
        val operations = mutableListOf<String>()
        var headVersion = 0
        var batchCount = 0
        var committedFiles = 0
        var failAfterCommitOnce = false
        var raceNextBatch = false

        override fun repository(repository: String): TelemetryArchiveRepository {
            operations += "META $repository"
            return metadata
        }

        override fun tree(repository: String, branch: String): TelemetryArchiveTreeSnapshot {
            operations += "TREE $branch"
            val fileShas = files.mapValues { (_, bytes) -> gitBlobSha1(bytes) }
            return TelemetryArchiveTreeSnapshot("head-$headVersion", "tree-$headVersion", fileShas)
        }

        override fun appendBatch(
            repository: String,
            branch: String,
            snapshot: TelemetryArchiveTreeSnapshot,
            files: List<TelemetryArchiveBatchFile>,
        ): Boolean {
            operations += "BATCH $branch size=${files.size} force=false"
            if (raceNextBatch) {
                raceNextBatch = false
                operations += "RACE concurrent-commit"
                headVersion++
                return false
            }
            if (snapshot.headSha != "head-$headVersion") return false
            check(files.none { it.path in this.files }) { "batch attempted to overwrite an existing path" }
            files.forEach { this.files[it.path] = it.content.copyOf() }
            headVersion++
            batchCount++
            committedFiles += files.size
            if (failAfterCommitOnce) {
                failAfterCommitOnce = false
                throw TelemetryArchiveSyncException("simulated timeout after successful batch commit")
            }
            return true
        }

        private fun gitBlobSha1(bytes: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-1")
            digest.update("blob ${bytes.size}\u0000".toByteArray(Charsets.UTF_8))
            return digest.digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }
}
