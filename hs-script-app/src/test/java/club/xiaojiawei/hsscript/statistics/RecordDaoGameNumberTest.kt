package club.xiaojiawei.hsscript.statistics

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.sql.DriverManager
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class RecordDaoGameNumberTest {

    @Test
    fun `record round-trip preserves canonical all-match ordinal`() {
        val database = Files.createTempFile("record-game-number-", ".db")
        try {
            val dao = RecordDao(database.toString())
            val record = dao.insert(
                Record(
                    gameNumber = 133,
                    strategyId = "strategy",
                    strategyName = "strategy",
                    runMode = RunModeEnum.STANDARD,
                    result = true,
                    surrendered = false,
                    experience = 8,
                    startTime = LocalDateTime.of(2026, 9, 30, 10, 12),
                    endTime = LocalDateTime.of(2026, 9, 30, 10, 13),
                )
            )

            val loaded = dao.findById(record.id!!)
            assertNotNull(loaded)
            assertEquals(133, loaded.gameNumber)
            assertNotNull(record.telemetryId)
            assertEquals(record.telemetryId, loaded.telemetryId)

            dao.update(loaded.copy(experience = 9))
            assertEquals(record.telemetryId, dao.findById(record.id)?.telemetryId, "stats corrections must retain the same game identity")
        } finally {
            Files.deleteIfExists(database)
            Files.deleteIfExists(database.resolveSibling(database.fileName.toString() + "-journal"))
            Files.deleteIfExists(database.resolveSibling(database.fileName.toString() + "-wal"))
            Files.deleteIfExists(database.resolveSibling(database.fileName.toString() + "-shm"))
        }
    }

    @Test
    fun `legacy rows receive a persistent telemetry identity during schema migration`() {
        val database = Files.createTempFile("record-telemetry-migration-", ".db")
        val preMigrationBackup = Files.createTempFile("record-telemetry-backup-", ".db")
        try {
            DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("""
                        CREATE TABLE records (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            strategy_id TEXT NOT NULL,
                            strategy_name TEXT NOT NULL,
                            run_mode TEXT NOT NULL,
                            result INTEGER NOT NULL,
                            surrendered INTEGER,
                            experience INTEGER NOT NULL,
                            start_time INTEGER NOT NULL,
                            end_time INTEGER NOT NULL
                        )
                    """.trimIndent())
                    statement.executeUpdate("""
                        INSERT INTO records (strategy_id, strategy_name, run_mode, result, surrendered, experience, start_time, end_time)
                        VALUES ('strategy', 'legacy', 'CASUAL', 1, 0, 3, 100, 200)
                    """.trimIndent())
                }
            }
            Files.copy(database, preMigrationBackup, StandardCopyOption.REPLACE_EXISTING)

            val migrated = requireNotNull(RecordDao(database.toString()).findById(1))
            assertNotNull(migrated.telemetryId)
            val reopened = RecordDao(database.toString()).findById(1)
            assertEquals(migrated.telemetryId, reopened?.telemetryId)

            val restoredPreMigrationBackup = RecordDao(preMigrationBackup.toString()).findById(1)
            assertEquals(
                migrated.telemetryId,
                restoredPreMigrationBackup?.telemetryId,
                "re-migrating the same pre-feature backup must recreate the same legacy identity",
            )
        } finally {
            Files.deleteIfExists(database)
            Files.deleteIfExists(preMigrationBackup)
            Files.deleteIfExists(database.resolveSibling(database.fileName.toString() + "-journal"))
            Files.deleteIfExists(database.resolveSibling(database.fileName.toString() + "-wal"))
            Files.deleteIfExists(database.resolveSibling(database.fileName.toString() + "-shm"))
            Files.deleteIfExists(preMigrationBackup.resolveSibling(preMigrationBackup.fileName.toString() + "-journal"))
            Files.deleteIfExists(preMigrationBackup.resolveSibling(preMigrationBackup.fileName.toString() + "-wal"))
            Files.deleteIfExists(preMigrationBackup.resolveSibling(preMigrationBackup.fileName.toString() + "-shm"))
        }
    }
}
