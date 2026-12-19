package club.xiaojiawei.hsscriptcardsdk.util

import club.xiaojiawei.hsscriptbase.config.log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * Automatic card database updater.
 *
 * Source: HearthstoneJSON zhCN full card list (same locale as the shipped
 * hs_cards.db). Checks at startup (after a short delay, off the launch
 * path) and then daily. A conditional request (ETag / Last-Modified)
 * makes the common no-change check a 304 with no download. New data is
 * validated (schema, unique ids, count floor, no >5% shrink), merged
 * into a copy of the current DB (upstream rows overwrite, local-only
 * legacy/token rows are retained), integrity-checked, backed up, and
 * atomically swapped in. Any failure keeps the old DB untouched; if the
 * live DB file is locked, the validated DB is staged as `.pending` and
 * applied at next startup before queries begin.
 */
object CardDatabaseAutoUpdater {

    const val SOURCE_URL = "https://api.hearthstonejson.com/v1/latest/zhCN/cards.json"
    const val CHECK_INTERVAL_HOURS = 24L
    private const val MIN_UPSTREAM_CARDS = 30_000
    private const val MAX_BACKUPS = 3

    data class FetchResult(
        val status: Int,
        val bytes: ByteArray? = null,
        val etag: String? = null,
        val lastModified: String? = null,
    )

    fun interface Fetcher {
        fun fetch(etag: String?, lastModified: String?): FetchResult
    }

    data class UpdateResult(
        val status: String,
        val checkedAtEpochMs: Long,
        val etag: String? = null,
        val lastModified: String? = null,
        val sha256: String? = null,
        val upstreamCount: Int = 0,
        val totalCount: Int = 0,
        val newCount: Int = 0,
        val changedCount: Int = 0,
        val retainedLegacyCount: Int = 0,
        val detail: String = "",
    )

    @Volatile
    var lastResult: UpdateResult? = null
        private set

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "card-db-auto-update").apply { isDaemon = true }
    }
    @Volatile private var started = false

    private fun metadataPath(dbPath: Path): Path =
        dbPath.resolveSibling(dbPath.name + ".update.json")

    private fun pendingPath(dbPath: Path): Path =
        dbPath.resolveSibling(dbPath.name + ".pending")

    private fun pendingMetadataPath(dbPath: Path): Path =
        dbPath.resolveSibling(dbPath.name + ".pending.json")

    /** Start startup + daily checks. Idempotent. */
    @Synchronized
    fun start(dbPath: Path, proxy: Proxy? = null) = start(dbPath) { proxy }

    @Synchronized
    fun start(dbPath: Path, proxySupplier: () -> Proxy?) {
        if (started) return
        started = true
        runCatching { applyPending(dbPath) }
            .onFailure { log.error(it) { "CARD_DB_AUTO_UPDATE pending apply failed, keeping current DB" } }
        var metadata = readMetadata(metadataPath(dbPath))
        if (metadata.isEmpty()) metadata = readSeedMetadata(dbPath)
        // Metadata is only trusted if the live DB still matches its count;
        // a rolled-back DB forces a full re-merge instead of 304/sha skip.
        val metadataTotal = metadata["totalCount"]?.toIntOrNull()
        if (metadataTotal != null && metadataTotal > 0 && dbCardCount(dbPath) != metadataTotal) {
            log.info { "CARD_DB_AUTO_UPDATE metadata/DB count mismatch, forcing re-merge" }
            metadata = emptyMap()
        }
        val lastCheck = metadata["lastCheckEpochMs"]?.toLongOrNull() ?: 0L
        val dueInSec = if (lastCheck == 0L) 30L else
            ((lastCheck + CHECK_INTERVAL_HOURS * 3600_000L - System.currentTimeMillis()) / 1000)
                .coerceIn(30L, CHECK_INTERVAL_HOURS * 3600)
        scheduler.scheduleWithFixedDelay(
            {
                val result = runCatching {
                    checkAndUpdate(dbPath, fetcher = httpFetcher(runCatching { proxySupplier() }.getOrNull()))
                }.onFailure { log.error(it) { "CARD_DB_AUTO_UPDATE scheduled check failed" } }.getOrNull()
                if (result != null && result.status.endsWith("_FAILED")) {
                    scheduler.schedule({
                        runCatching {
                            checkAndUpdate(dbPath, force = true,
                                fetcher = httpFetcher(runCatching { proxySupplier() }.getOrNull()))
                        }.onFailure { log.error(it) { "CARD_DB_AUTO_UPDATE retry failed" } }
                    }, 3600, TimeUnit.SECONDS)
                }
            },
            dueInSec, CHECK_INTERVAL_HOURS * 3600, TimeUnit.SECONDS,
        )
        log.info { "CARD_DB_AUTO_UPDATE scheduled source=$SOURCE_URL intervalHours=$CHECK_INTERVAL_HOURS db=$dbPath" }
    }

    /** Manual force-check (developer settings button); still fully automatic thereafter. */
    fun checkAsync(dbPath: Path, proxy: Proxy? = null) {
        scheduler.execute {
            runCatching { checkAndUpdate(dbPath, force = true, fetcher = httpFetcher(proxy)) }
                .onFailure { log.error(it) { "CARD_DB_AUTO_UPDATE force check failed" } }
        }
    }

    fun httpFetcher(proxy: Proxy? = null): Fetcher = Fetcher { etag, lastModified ->
        val url = URI(SOURCE_URL).toURL()
        val connection = (if (proxy != null) url.openConnection(proxy) else url.openConnection()) as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "hs-script card-db-auto-update")
        etag?.let { connection.setRequestProperty("If-None-Match", it) }
        lastModified?.let { connection.setRequestProperty("If-Modified-Since", it) }
        val status = connection.responseCode
        val bytes = if (status == 200) connection.inputStream.use { it.readBytes() } else null
        FetchResult(status, bytes, connection.getHeaderField("ETag"), connection.getHeaderField("Last-Modified"))
    }

    fun checkAndUpdate(
        dbPath: Path,
        force: Boolean = false,
        fetcher: Fetcher,
        nowEpochMs: Long = System.currentTimeMillis(),
        minUpstreamCards: Int = MIN_UPSTREAM_CARDS,
    ): UpdateResult {
        var metadata = readMetadata(metadataPath(dbPath))
        if (metadata.isEmpty()) metadata = readSeedMetadata(dbPath)
        // Metadata is only trusted if the live DB still matches its count;
        // a rolled-back DB forces a full re-merge instead of 304/sha skip.
        val metadataTotal = metadata["totalCount"]?.toIntOrNull()
        if (metadataTotal != null && metadataTotal > 0 && dbCardCount(dbPath) != metadataTotal) {
            log.info { "CARD_DB_AUTO_UPDATE metadata/DB count mismatch, forcing re-merge" }
            metadata = emptyMap()
        }
        val lastCheck = metadata["lastCheckEpochMs"]?.toLongOrNull() ?: 0L
        if (!force && lastCheck > 0 && nowEpochMs - lastCheck < CHECK_INTERVAL_HOURS * 3600_000L) {
            return record(UpdateResult("SKIPPED_NOT_DUE", nowEpochMs, metadata["etag"], metadata["lastModified"],
                metadata["sha256"], detail = "lastCheck=$lastCheck"))
        }
        val fetched = try {
            fetcher.fetch(metadata["etag"], metadata["lastModified"])
        } catch (e: Exception) {
            log.error(e) { "CARD_DB_AUTO_UPDATE fetch failed, keeping current DB" }
            return record(UpdateResult("FETCH_FAILED", nowEpochMs, detail = e.message ?: e.javaClass.simpleName))
        }
        if (fetched.status == 304) {
            writeMetadata(metadataPath(dbPath), metadata + ("lastCheckEpochMs" to nowEpochMs.toString()))
            log.info { "CARD_DB_AUTO_UPDATE up-to-date etag=${fetched.etag ?: metadata["etag"]} lastModified=${fetched.lastModified ?: metadata["lastModified"]}" }
            return record(UpdateResult("UP_TO_DATE", nowEpochMs, fetched.etag ?: metadata["etag"],
                fetched.lastModified ?: metadata["lastModified"], metadata["sha256"]))
        }
        val bytes = fetched.bytes
        if (fetched.status != 200 || bytes == null || bytes.isEmpty()) {
            log.error { "CARD_DB_AUTO_UPDATE unexpected status=${fetched.status}, keeping current DB" }
            return record(UpdateResult("FETCH_FAILED", nowEpochMs, detail = "status=${fetched.status}"))
        }
        val sha = sha256(bytes)
        if (sha == metadata["sha256"]) {
            writeMetadata(metadataPath(dbPath), metadata + mapOf(
                "lastCheckEpochMs" to nowEpochMs.toString(),
                "etag" to (fetched.etag ?: metadata["etag"] ?: ""), "lastModified" to (fetched.lastModified ?: metadata["lastModified"] ?: "")))
            log.info { "CARD_DB_AUTO_UPDATE up-to-date sha256=$sha" }
            return record(UpdateResult("UP_TO_DATE", nowEpochMs, fetched.etag, fetched.lastModified, sha))
        }
        val cards = try {
            parseAndValidate(bytes, minUpstreamCards)
        } catch (e: Exception) {
            log.error(e) { "CARD_DB_AUTO_UPDATE validation failed, keeping current DB" }
            return record(UpdateResult("VALIDATION_FAILED", nowEpochMs, fetched.etag, fetched.lastModified, sha,
                detail = e.message ?: e.javaClass.simpleName))
        }
        return try {
            val merged = mergeIntoCopy(dbPath, cards)
            val newMetadata = mapOf(
                "source" to SOURCE_URL,
                "lastCheckEpochMs" to nowEpochMs.toString(),
                "lastUpdateEpochMs" to nowEpochMs.toString(),
                "etag" to (fetched.etag ?: ""),
                "lastModified" to (fetched.lastModified ?: ""),
                "sha256" to sha,
                "upstreamCount" to cards.size.toString(),
                "totalCount" to merged.totalCount.toString(),
            )
            val applied = swapIn(dbPath, merged.tempDb)
            if (applied) {
                runCatching { Files.deleteIfExists(pendingPath(dbPath)) }
                runCatching { Files.deleteIfExists(pendingMetadataPath(dbPath)) }
                writeMetadata(metadataPath(dbPath), newMetadata)
                pruneBackups(dbPath)
                log.info {
                    "CARD_DB_AUTO_UPDATE updated upstream=${cards.size} total=${merged.totalCount} " +
                        "new=${merged.newCount} changed=${merged.changedCount} retainedLegacy=${merged.retainedLegacyCount} " +
                        "etag=${fetched.etag} lastModified=${fetched.lastModified} sha256=$sha"
                }
                record(UpdateResult("UPDATED", nowEpochMs, fetched.etag, fetched.lastModified, sha,
                    cards.size, merged.totalCount, merged.newCount, merged.changedCount, merged.retainedLegacyCount))
            } else {
                Files.move(merged.tempDb, pendingPath(dbPath), StandardCopyOption.REPLACE_EXISTING)
                writeMetadata(pendingMetadataPath(dbPath), newMetadata)
                pruneBackups(dbPath)
                log.info { "CARD_DB_AUTO_UPDATE staged pending (DB locked), applies next startup upstream=${cards.size}" }
                record(UpdateResult("STAGED_PENDING_RESTART", nowEpochMs, fetched.etag, fetched.lastModified, sha,
                    cards.size, merged.totalCount, merged.newCount, merged.changedCount, merged.retainedLegacyCount))
            }
        } catch (e: Exception) {
            log.error(e) { "CARD_DB_AUTO_UPDATE merge/swap failed, keeping current DB" }
            record(UpdateResult("UPDATE_FAILED", nowEpochMs, fetched.etag, fetched.lastModified, sha,
                cards.size, detail = e.message ?: e.javaClass.simpleName))
        }
    }

    /** Apply a staged pending DB at startup. Returns true if applied. */
    fun applyPending(dbPath: Path): Boolean {
        val pending = pendingPath(dbPath)
        if (!pending.isRegularFile()) return false
        val pendingMeta = readMetadata(pendingMetadataPath(dbPath))
        val currentMeta = readMetadata(metadataPath(dbPath))
        val pendingUpdate = pendingMeta["lastUpdateEpochMs"]?.toLongOrNull() ?: 0L
        val currentUpdate = currentMeta["lastUpdateEpochMs"]?.toLongOrNull() ?: 0L
        if (pendingUpdate in 1..currentUpdate || pendingMeta["sha256"] == currentMeta["sha256"] && pendingMeta["sha256"] != null) {
            log.info { "CARD_DB_AUTO_UPDATE discarding stale pending DB" }
            Files.deleteIfExists(pending); Files.deleteIfExists(pendingMetadataPath(dbPath))
            return false
        }
        validateDbFile(pending)
        backup(dbPath)
        moveReplace(pending, dbPath)
        val pendingMetaFile = pendingMetadataPath(dbPath)
        if (pendingMetaFile.isRegularFile()) {
            Files.move(pendingMetaFile, metadataPath(dbPath), StandardCopyOption.REPLACE_EXISTING)
        }
        pruneBackups(dbPath)
        log.info { "CARD_DB_AUTO_UPDATE applied pending DB at startup db=$dbPath" }
        return true
    }

    // ---- internals ----

    private fun record(result: UpdateResult): UpdateResult {
        lastResult = result
        return result
    }

    private data class Merged(val tempDb: Path, val totalCount: Int, val newCount: Int,
                              val changedCount: Int, val retainedLegacyCount: Int)

    private fun parseAndValidate(bytes: ByteArray, minUpstreamCards: Int): List<JsonObject> {
        val root = Json.parseToJsonElement(bytes.decodeToString())
        val array: JsonArray = root.jsonArray
        require(array.size >= minUpstreamCards) { "upstream card count ${array.size} < $minUpstreamCards" }
        val cards = array.map { it.jsonObject }
        val ids = HashSet<String>(cards.size)
        for (card in cards) {
            val id = card.str("id")
            require(!id.isNullOrBlank()) { "card without id" }
            require(ids.add(id)) { "duplicate card id $id" }
            require(!card.str("name").isNullOrBlank()) { "card $id without name" }
            require(!card.str("set").isNullOrBlank()) { "card $id without set" }
            require((card.int("dbfId") ?: 0) > 0) { "card $id without dbfId" }
        }
        if (cards.size >= 1000) {
            // Aggregate presence guards: a renamed/retyped upstream field
            // must fail validation instead of silently zeroing a column.
            val guards = mapOf("cost" to 0.50, "attack" to 0.20, "health" to 0.25,
                "cardClass" to 0.60, "type" to 0.90, "text" to 0.60, "mechanics" to 0.20)
            for ((field, minRate) in guards) {
                val rate = cards.count { it[field] != null }.toDouble() / cards.size
                require(rate >= minRate) { "field $field presence $rate < $minRate" }
            }
            val zhRate = cards.count { card ->
                card.str("name")?.any { it in '\u4e00'..'\u9fff' } == true
            }.toDouble() / cards.size
            require(zhRate >= 0.80) { "zhCN name rate $zhRate < 0.80 (wrong locale?)" }
        }
        return cards
    }

    private fun mergeIntoCopy(dbPath: Path, cards: List<JsonObject>): Merged {
        require(dbPath.isRegularFile()) { "current DB missing: $dbPath" }
        val tempDb = dbPath.resolveSibling(dbPath.name + ".update-tmp")
        Files.copy(dbPath, tempDb, StandardCopyOption.REPLACE_EXISTING)
        var newCount = 0
        var changedCount = 0
        var totalCount = 0
        var retainedLegacy = 0
        try {
            DriverManager.getConnection("jdbc:sqlite:${tempDb.toAbsolutePath()}").use { connection ->
                val existing = HashMap<String, List<String>>()
                connection.createStatement().use { statement ->
                    statement.executeQuery(
                        "select cardId,artist,attack,health,cardClass,cost,dbfId,flavor,isMiniSet,name,rarity,cardSet,spellSchool,text,type,mechanics,race,races from cards"
                    ).use { rs ->
                        while (rs.next()) {
                            existing[rs.getString(1)] = (2..18).map { rs.getString(it) ?: "" }
                        }
                    }
                }
                require(cards.size >= existing.size * 0.95) {
                    "upstream count ${cards.size} shrinks >5% vs current ${existing.size}"
                }
                val upstreamIds = cards.mapTo(HashSet()) { it.str("id")!! }
                retainedLegacy = existing.keys.count { it !in upstreamIds }
                connection.autoCommit = false
                connection.prepareStatement(
                    """
                    insert into cards(cardId,artist,attack,health,cardClass,cost,dbfId,flavor,isMiniSet,name,rarity,cardSet,spellSchool,text,type,mechanics,race,races)
                    values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    on conflict(cardId) do update set artist=excluded.artist,attack=excluded.attack,health=excluded.health,
                      cardClass=excluded.cardClass,cost=excluded.cost,dbfId=excluded.dbfId,flavor=excluded.flavor,
                      isMiniSet=excluded.isMiniSet,name=excluded.name,rarity=excluded.rarity,cardSet=excluded.cardSet,
                      spellSchool=excluded.spellSchool,text=excluded.text,type=excluded.type,mechanics=excluded.mechanics,
                      race=excluded.race,races=excluded.races
                    """.trimIndent()
                ).use { ps ->
                    for (card in cards) {
                        val row = mappedRow(card)
                        val old = existing[row[0]]
                        when {
                            old == null -> newCount++
                            old != row.drop(1) -> changedCount++
                        }
                        row.forEachIndexed { index, value ->
                            when (index) {
                                2, 3, 5, 6 -> ps.setInt(index + 1, value.toIntOrNull() ?: 0)
                                8 -> ps.setInt(index + 1, value.toIntOrNull() ?: 0)
                                else -> ps.setString(index + 1, value)
                            }
                        }
                        ps.addBatch()
                    }
                    ps.executeBatch()
                }
                connection.commit()
                connection.createStatement().use { statement ->
                    statement.executeQuery("select count(*) from cards").use { rs ->
                        check(rs.next()); totalCount = rs.getInt(1)
                    }
                }
            }
            validateDbFile(tempDb)
            check(totalCount >= cards.size) { "merged count $totalCount < upstream ${cards.size}" }
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tempDb) }
            throw e
        }
        return Merged(tempDb, totalCount, newCount, changedCount, retainedLegacy)
    }

    private fun mappedRow(card: JsonObject): List<String> = listOf(
        card.str("id") ?: "",
        card.str("artist") ?: "",
        (card.int("attack") ?: 0).toString(),
        (card.int("health") ?: 0).toString(),
        card.str("cardClass") ?: "",
        (card.int("cost") ?: 0).toString(),
        (card.int("dbfId") ?: 0).toString(),
        card.str("flavor") ?: "",
        if (card["isMiniSet"]?.jsonPrimitive?.booleanOrNull == true) "1" else "0",
        card.str("name") ?: "",
        card.str("rarity") ?: "",
        card.str("set") ?: "",
        card.str("spellSchool") ?: "",
        card.str("text") ?: "",
        card.str("type") ?: "",
        card.strList("mechanics"),
        card.str("race") ?: "",
        card.strList("races"),
    )

    private fun validateDbFile(path: Path) {
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("pragma integrity_check").use { rs ->
                    check(rs.next() && rs.getString(1) == "ok") { "integrity_check failed for $path" }
                }
                statement.executeQuery("select count(*) from cards").use { rs ->
                    check(rs.next() && rs.getInt(1) > 0) { "cards table empty in $path" }
                }
            }
        }
    }

    private fun swapIn(dbPath: Path, tempDb: Path): Boolean {
        try { backup(dbPath) } catch (e: Exception) {
            log.info { "CARD_DB_AUTO_UPDATE backup failed (${e.message}), staging pending" }
            return false
        }
        return try {
            moveReplace(tempDb, dbPath)
            true
        } catch (e: Exception) {
            log.info { "CARD_DB_AUTO_UPDATE swap deferred (${e.message})" }
            false
        }
    }

    private fun moveReplace(from: Path, to: Path) {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun backup(dbPath: Path) {
        if (!dbPath.isRegularFile()) return
        val stamp = Instant.now().toString().replace(":", "").replace(".", "")
        Files.copy(dbPath, dbPath.resolveSibling("${dbPath.name}.backup-auto-$stamp.bak"),
            StandardCopyOption.REPLACE_EXISTING)
    }

    private fun pruneBackups(dbPath: Path) {
        val dir = dbPath.parent ?: return
        val backups = Files.list(dir).use { stream ->
            stream.filter { it.name.startsWith(dbPath.name + ".backup-auto-") }
                .sorted(compareByDescending { Files.getLastModifiedTime(it) })
                .toList()
        }
        backups.drop(MAX_BACKUPS).forEach { runCatching { Files.deleteIfExists(it) } }
    }

    private fun readSeedMetadata(dbPath: Path): Map<String, String> {
        val seed = dbPath.resolveSibling("card-db-version.json")
        if (!seed.isRegularFile()) return emptyMap()
        val raw = readMetadata(seed)
        if (raw.isEmpty()) return emptyMap()
        return mapOf(
            "etag" to (raw["etag"] ?: ""), "lastModified" to (raw["lastModified"] ?: ""),
            "sha256" to (raw["upstreamSha256"] ?: raw["sha256"] ?: ""),
            "totalCount" to (raw["totalCount"] ?: ""),
        ).filterValues { it.isNotEmpty() }
    }

    private fun dbCardCount(dbPath: Path): Int = runCatching {
        DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select count(*) from cards").use { rs -> if (rs.next()) rs.getInt(1) else -1 }
            }
        }
    }.getOrDefault(-1)

    private fun readMetadata(path: Path): Map<String, String> {
        if (!path.isRegularFile()) return emptyMap()
        return runCatching {
            Json.parseToJsonElement(Files.readString(path)).jsonObject
                .mapValues { it.value.jsonPrimitive.contentOrNull ?: "" }
        }.getOrDefault(emptyMap())
    }

    private fun writeMetadata(path: Path, values: Map<String, String>) {
        val json = values.entries.joinToString(",\n") { (k, v) ->
            "  \"$k\": \"${v.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        }
        Files.writeString(path, "{\n$json\n}\n")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
    private fun JsonObject.strList(key: String): String =
        (this[key] as? JsonArray)?.joinToString(",") { it.jsonPrimitive.contentOrNull ?: "" } ?: ""
}
