package club.xiaojiawei.util

import club.xiaojiawei.hsscriptcardsdk.util.CardDatabaseAutoUpdater
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CardDatabaseAutoUpdaterTest {

    @TempDir lateinit var dir: Path

    private fun createDb(): Path {
        val db = dir.resolve("hs_cards.db")
        DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { c ->
            c.createStatement().use { s ->
                s.execute(
                    """create table cards(id integer primary key autoincrement,cardId text unique,artist text,
                    attack integer,health integer,cardClass text,cost integer,dbfId integer,flavor text,
                    isMiniSet boolean,name text,rarity text,cardSet text,spellSchool text,text text,type text,
                    mechanics text,race text,races text)"""
                )
                // Existing card that will receive a balance patch (cost 5 -> 4, attack 4 -> 3).
                s.execute("insert into cards(cardId,name,cost,attack,health,dbfId,cardSet,type,text,mechanics) values('JAIL_434','Old',5,4,3,1,'ESCAPEFROM_VIOLET_HOLD','MINION','old text','')")
                // Local-only legacy token, absent upstream: must be retained.
                s.execute("insert into cards(cardId,name,cost,attack,health,dbfId,cardSet,type) values('CFM_712_t02','Jade',2,2,2,2,'GANGS','MINION')")
            }
        }
        return db
    }

    private fun upstreamJson(): ByteArray = """
        [
          {"id":"JAIL_434","dbfId":1,"name":"Old","set":"ESCAPEFROM_VIOLET_HOLD","type":"MINION",
           "cardClass":"WARRIOR","rarity":"COMMON","cost":4,"attack":3,"health":3,
           "text":"new text","mechanics":["TAUNT"]},
          {"id":"BE_734","dbfId":130815,"name":"New Card","set":"BE","type":"MINION",
           "cardClass":"NEUTRAL","rarity":"RARE","cost":4,"attack":3,"health":2,
           "text":"battlecry","mechanics":["BATTLECRY"],"race":"ALL","races":["ALL"]}
        ]
    """.trimIndent().encodeToByteArray()

    private fun query(db: Path, sql: String): String? =
        DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { c ->
            c.createStatement().use { s -> s.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null } }
        }

    @Test
    fun newCardAndBalancePatchAppliedLegacyRetained() {
        val db = createDb()
        val result = CardDatabaseAutoUpdater.checkAndUpdate(
            db, force = true,
            fetcher = { _, _ -> CardDatabaseAutoUpdater.FetchResult(200, upstreamJson(), "\"etag1\"", "Tue, 15 Dec 2026 20:41:19 GMT") },
            nowEpochMs = 1_000_000L, minUpstreamCards = 2,
        )
        assertEquals("UPDATED", result.status)
        assertEquals(1, result.newCount)
        assertEquals(1, result.changedCount)
        assertEquals(1, result.retainedLegacyCount)
        assertEquals(3, result.totalCount)
        assertEquals("4", query(db, "select cost from cards where cardId='JAIL_434'"))
        assertEquals("3", query(db, "select attack from cards where cardId='JAIL_434'"))
        assertEquals("new text", query(db, "select text from cards where cardId='JAIL_434'"))
        assertEquals("New Card", query(db, "select name from cards where cardId='BE_734'"))
        assertEquals("Jade", query(db, "select name from cards where cardId='CFM_712_t02'"))
        assertTrue(Files.exists(dir.resolve("hs_cards.db.update.json")))
        assertTrue(Files.list(dir).use { it.anyMatch { p -> p.fileName.toString().contains(".backup-auto-") } })
    }

    @Test
    fun corruptDownloadKeepsOldDb() {
        val db = createDb()
        val before = Files.readAllBytes(db)
        val result = CardDatabaseAutoUpdater.checkAndUpdate(
            db, force = true,
            fetcher = { _, _ -> CardDatabaseAutoUpdater.FetchResult(200, "not json".encodeToByteArray(), "\"bad\"", null) },
            nowEpochMs = 2_000_000L, minUpstreamCards = 2,
        )
        assertEquals("VALIDATION_FAILED", result.status)
        assertTrue(before.contentEquals(Files.readAllBytes(db)))
    }

    @Test
    fun notModifiedAndNotDueSkip() {
        val db = createDb()
        val first = CardDatabaseAutoUpdater.checkAndUpdate(
            db, force = true,
            fetcher = { _, _ -> CardDatabaseAutoUpdater.FetchResult(200, upstreamJson(), "\"etag1\"", null) },
            nowEpochMs = 3_000_000L, minUpstreamCards = 2,
        )
        assertEquals("UPDATED", first.status)
        // Within 24h: no fetch at all.
        val skipped = CardDatabaseAutoUpdater.checkAndUpdate(
            db, force = false,
            fetcher = { _, _ -> error("must not fetch") },
            nowEpochMs = 3_000_000L + 3600_000L, minUpstreamCards = 2,
        )
        assertEquals("SKIPPED_NOT_DUE", skipped.status)
        // After 24h: conditional request, 304 = up to date.
        var seenEtag: String? = null
        val notModified = CardDatabaseAutoUpdater.checkAndUpdate(
            db, force = false,
            fetcher = { etag, _ -> seenEtag = etag; CardDatabaseAutoUpdater.FetchResult(304, null, etag, null) },
            nowEpochMs = 3_000_000L + 25 * 3600_000L, minUpstreamCards = 2,
        )
        assertEquals("UP_TO_DATE", notModified.status)
        assertEquals("\"etag1\"", seenEtag)
    }

    @Test
    fun stalePendingDiscarded() {
        val db = createDb()
        Files.copy(db, dir.resolve("hs_cards.db.pending"))
        Files.writeString(dir.resolve("hs_cards.db.pending.json"),
            "{\"lastUpdateEpochMs\":\"100\",\"sha256\":\"old\"}")
        Files.writeString(dir.resolve("hs_cards.db.update.json"),
            "{\"lastUpdateEpochMs\":\"200\",\"sha256\":\"new\"}")
        assertEquals(false, CardDatabaseAutoUpdater.applyPending(db))
        assertEquals(false, Files.exists(dir.resolve("hs_cards.db.pending")))
    }

    @Test
    fun fieldLossRejected() {
        val db = createDb()
        val cards = (1..1000).joinToString(",") { i ->
            "{\"id\":\"X_$i\",\"dbfId\":$i,\"name\":\"\u5361$i\",\"set\":\"BE\",\"type\":\"MINION\"}" }
        val result = CardDatabaseAutoUpdater.checkAndUpdate(
            db, force = true,
            fetcher = { _, _ -> CardDatabaseAutoUpdater.FetchResult(200, "[$cards]".encodeToByteArray(), null, null) },
            nowEpochMs = 4_000_000L, minUpstreamCards = 1000,
        )
        assertEquals("VALIDATION_FAILED", result.status)
    }

    @Test
    fun pendingAppliedAtStartup() {
        val db = createDb()
        // Stage a pending DB manually (simulating locked-file swap deferral).
        val pending = dir.resolve("hs_cards.db.pending")
        Files.copy(db, pending)
        DriverManager.getConnection("jdbc:sqlite:${pending.toAbsolutePath()}").use { c ->
            c.createStatement().use { s ->
                s.execute("insert into cards(cardId,name,cost,dbfId,cardSet,type) values('BE_734','New Card',4,130815,'BE','MINION')")
            }
        }
        assertTrue(CardDatabaseAutoUpdater.applyPending(db))
        assertEquals("New Card", query(db, "select name from cards where cardId='BE_734'"))
    }
}
