package club.xiaojiawei.hsscript.statistics

import club.xiaojiawei.hsscript.consts.ZONE_OFFSET
import club.xiaojiawei.hsscriptbase.config.log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Properties
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture

/** Daily UI-summary snapshot. It contains aggregate metrics only and no account, opponent, deck, or card data. */
@Serializable
data class DailyTelemetrySnapshot(
    val schema: Int = 1,
    val channel: String,
    val date: String,
    /** A reset starts a new epoch; earlier snapshots remain immutable. */
    val epoch: String,
    val snapshotAt: String,
    val resetAt: String? = null,
    val totalGames: Int,
    val nonSurrenderGames: Int,
    val totalGameSeconds: Long,
    val wins: Int,
    val winRate: Double?,
    val experience: Int,
    val timedExperience: Int,
    val experiencePerMinute: Double?,
)

/** Requested-statistics-only contribution keyed by the source SQLite row identity. */
@Serializable
data class GameTelemetryContribution(
    val schema: Int = 1,
    /** Monotonic append-only correction revision for this stable telemetry identity. */
    val revision: Int = 1,
    val channel: String,
    val sourceRecordId: Int?,
    val sourceTelemetryId: String,
    val date: String,
    val strategy: String?,
    val surrendered: Boolean?,
    val won: Boolean,
    val executionSeconds: Long,
    val experience: Int,
    val timedExperience: Int,
)

data class TelemetryAggregate(
    val totalGames: Long,
    val nonSurrenderGames: Long,
    val totalGameSeconds: Long,
    val wins: Long,
    val winRate: Double?,
    val experience: Long,
    val timedExperience: Long,
    val experiencePerMinute: Double?,
)

/** Minimum retention is calendar-based. This archive currently has no age-pruning operation. */
internal object TelemetryArchiveRetentionPolicy {
    fun cutoffDate(today: LocalDate): LocalDate = today.minusYears(2)
    fun isInsideMinimumRetention(date: LocalDate, today: LocalDate): Boolean = !date.isBefore(cutoffDate(today))
}

internal object TelemetryArchivePath {
    fun resolve(localAppData: String?, userHome: String): Path {
        val base = localAppData?.takeIf(String::isNotBlank)?.let(Path::of)
            ?: Path.of(userHome, ".local", "share")
        return base.resolve("Hearthstone Script").resolve("telemetry-archive")
    }

    fun defaultRoot(): Path = resolve(System.getenv("LOCALAPPDATA"), System.getProperty("user.home"))
}

/** RecordDao persists LocalDateTime values at +08:00; normalize them to the UI/archive zone. */
internal fun LocalDateTime.toPacificInstantFromStoredRecord(): Instant =
    atZone(ZONE_OFFSET).withZoneSameInstant(DailySummaryStore.PACIFIC_ZONE).toInstant()

data class TelemetryArchiveRepository(val isPrivate: Boolean, val defaultBranch: String)

data class TelemetryArchiveTreeSnapshot(
    val headSha: String,
    val treeSha: String,
    /** Git blob SHA-1 values for every file on the selected branch. */
    val files: Map<String, String>,
)

data class TelemetryArchiveBatchFile(val path: String, val content: ByteArray)

/** Only read and create operations are exposed: there is no update, delete, or force-push API. */
interface TelemetryArchiveRemoteClient {
    fun repository(repository: String): TelemetryArchiveRepository
    fun tree(repository: String, branch: String): TelemetryArchiveTreeSnapshot
    /** Creates one commit and updates the branch only as a non-force fast-forward. */
    fun appendBatch(repository: String, branch: String, snapshot: TelemetryArchiveTreeSnapshot, files: List<TelemetryArchiveBatchFile>): Boolean
}

class TelemetryArchiveSyncException(message: String) : IllegalStateException(message)

/** Private, create-only Git Data API adapter backed by the user's `gh` keyring login. */
class GhCliTelemetryArchiveRemoteClient(
    private val executable: String = "gh",
    private val timeoutSeconds: Long = 30,
) : TelemetryArchiveRemoteClient {
    override fun repository(repository: String): TelemetryArchiveRepository {
        val output = run(listOf("api", "repos/$repository", "--jq", "[.private, .default_branch] | @tsv"))
        val parts = output.trim().split('\t')
        if (parts.size != 2) throw TelemetryArchiveSyncException("GitHub repository metadata response was malformed")
        return TelemetryArchiveRepository(parts[0].equals("true", ignoreCase = true), parts[1])
    }

    override fun tree(repository: String, branch: String): TelemetryArchiveTreeSnapshot {
        val ref = requestJson("api", "repos/$repository/git/ref/heads/$branch")
        val head = ref["object"]?.jsonObject?.get("sha")?.jsonPrimitive?.content
            ?: throw TelemetryArchiveSyncException("GitHub branch ref response was malformed")
        val commit = requestJson("api", "repos/$repository/git/commits/$head")
        val treeSha = commit["tree"]?.jsonObject?.get("sha")?.jsonPrimitive?.content
            ?: throw TelemetryArchiveSyncException("GitHub commit tree response was malformed")
        val tree = requestJson("api", "repos/$repository/git/trees/$treeSha?recursive=1")
        if (tree["truncated"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true) {
            throw TelemetryArchiveSyncException("GitHub archive tree was truncated; refusing incomplete reconciliation")
        }
        val files = tree["tree"]?.jsonArray?.associateNotNull { entry ->
            val item = entry.jsonObject
            val path = item["path"]?.jsonPrimitive?.content
            val sha = item["sha"]?.jsonPrimitive?.content
            val type = item["type"]?.jsonPrimitive?.content
            if (path != null && sha != null && type == "blob") path to sha else null
        } ?: throw TelemetryArchiveSyncException("GitHub tree response was malformed")
        return TelemetryArchiveTreeSnapshot(head, treeSha, files)
    }

    override fun appendBatch(
        repository: String,
        branch: String,
        snapshot: TelemetryArchiveTreeSnapshot,
        files: List<TelemetryArchiveBatchFile>,
    ): Boolean {
        require(files.isNotEmpty())
        if (files.any { it.path in snapshot.files }) {
            throw TelemetryArchiveSyncException("Refusing to add an archive path already present in the base tree")
        }
        val treeEntries = files.map { file ->
            val text = runCatching { StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(file.content)).toString() }
                .getOrElse { throw TelemetryArchiveSyncException("Archive file is not valid UTF-8") }
            GitTreeInput(path = file.path, mode = "100644", type = "blob", content = text)
        }
        val treePayload = Json.encodeToString(GitTreeRequest(snapshot.treeSha, treeEntries))
        val newTree = requestJson("api", "--method", "POST", "repos/$repository/git/trees", "--input", "-", stdin = treePayload)
        val newTreeSha = newTree["sha"]?.jsonPrimitive?.content
            ?: throw TelemetryArchiveSyncException("GitHub tree creation response was malformed")
        val commitMessage = "Append telemetry archive batch (${files.size} files)"
        val commitPayload = Json.encodeToString(GitCommitRequest(commitMessage, newTreeSha, listOf(snapshot.headSha)))
        val newCommit = requestJson("api", "--method", "POST", "repos/$repository/git/commits", "--input", "-", stdin = commitPayload)
        val newCommitSha = newCommit["sha"]?.jsonPrimitive?.content
            ?: throw TelemetryArchiveSyncException("GitHub commit creation response was malformed")
        val refPayload = Json.encodeToString(GitRefUpdate(newCommitSha, force = false))
        val (exitCode, output) = execute(
            listOf("api", "--method", "PATCH", "repos/$repository/git/refs/heads/$branch", "--input", "-"),
            refPayload,
        )
        if (exitCode == 0) return true
        if (output.contains("HTTP 409", true) || output.contains("HTTP 422", true) || output.contains("fast-forward", true)) return false
        throw TelemetryArchiveSyncException(sanitize(output))
    }

    private fun requestJson(vararg arguments: String, stdin: String? = null): kotlinx.serialization.json.JsonObject {
        val (exitCode, output) = execute(arguments.toList(), stdin)
        if (exitCode != 0) throw TelemetryArchiveSyncException(sanitize(output))
        return runCatching { Json.parseToJsonElement(output).jsonObject }
            .getOrElse { throw TelemetryArchiveSyncException("GitHub API returned malformed JSON") }
    }

    private fun run(arguments: List<String>): String {
        val (exitCode, output) = execute(arguments)
        if (exitCode != 0) throw TelemetryArchiveSyncException(sanitize(output))
        return output
    }

    /** Drain output concurrently so both the timeout and pipe capacity are effective. */
    private fun execute(arguments: List<String>, stdin: String? = null): Pair<Int, String> {
        val process = start(arguments)
        val outputFuture = CompletableFuture.supplyAsync {
            process.inputStream.use { it.readBytes() }
        }
        if (stdin != null) {
            runCatching { process.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { it.write(stdin) } }
                .onFailure { process.destroyForcibly(); throw TelemetryArchiveSyncException("GitHub CLI input failed") }
        }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            outputFuture.cancel(true)
            throw TelemetryArchiveSyncException("GitHub CLI request timed out")
        }
        val output = runCatching { String(outputFuture.get(2, TimeUnit.SECONDS), StandardCharsets.UTF_8) }
            .getOrElse { throw TelemetryArchiveSyncException("GitHub CLI output could not be collected") }
        return process.exitValue() to output
    }

    private fun start(arguments: List<String>): Process = ProcessBuilder(listOf(executable) + arguments)
        .redirectErrorStream(true)
        .start()

    private fun sanitize(text: String): String = text
        .replace(Regex("(?i)(gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,})"), "<redacted>")
        .take(500)
}

@Serializable private data class GitTreeRequest(val base_tree: String, val tree: List<GitTreeInput>)
@Serializable private data class GitTreeInput(val path: String, val mode: String, val type: String, val content: String)
@Serializable private data class GitCommitRequest(val message: String, val tree: String, val parents: List<String>)
@Serializable private data class GitRefUpdate(val sha: String, val force: Boolean)

private inline fun <T, K, V> Iterable<T>.associateNotNull(transform: (T) -> Pair<K, V>?): Map<K, V> =
    mapNotNull(transform).toMap()

/** Idempotent uploader; existing identical paths are accepted, differing content is never overwritten. */
class TelemetryArchiveOutboxSync(
    private val root: Path,
    private val repository: String = System.getenv("HS_SCRIPT_TELEMETRY_ARCHIVE_REPO")
        ?.takeIf(String::isNotBlank) ?: "HaozhanSun/Hearthstone-Telemetry-Archive",
    private val client: TelemetryArchiveRemoteClient = GhCliTelemetryArchiveRemoteClient(),
    private val progress: (String) -> Unit = { message -> log.info { message } },
) {
    private data class LocalFile(val relative: String, val remotePath: String, val bytes: ByteArray, val sha256: String)

    fun syncPending(): Int {
        require(repository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) { "Invalid telemetry archive repository name" }
        require(repository.equals("HaozhanSun/Hearthstone-Telemetry-Archive", ignoreCase = true)) {
            "Telemetry archive sync only permits the approved private repository"
        }
        if (!Files.isDirectory(root)) return 0
        val syncedStatePath = root.resolve(".remote-sync.properties")
        val syncedState = Properties().also { state ->
            if (Files.isRegularFile(syncedStatePath)) runCatching {
                Files.newBufferedReader(syncedStatePath, StandardCharsets.UTF_8).use(state::load)
            }
        }
        val files = Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") && it != syncedStatePath }
                .sorted().toList()
        }
        if (files.isEmpty()) return 0
        val localFiles = files.map { file ->
            val relative = root.relativize(file).joinToString("/") { it.toString() }
            val bytes = Files.readAllBytes(file)
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
            LocalFile(relative, "telemetry-archive/$relative", bytes, hash)
        }
        if (localFiles.isEmpty()) return 0
        val metadata = client.repository(repository)
        if (!metadata.isPrivate || metadata.defaultBranch != "main") {
            throw TelemetryArchiveSyncException("Archive target must be private and use default branch main")
        }
        var uploaded = 0
        var reconciled = 0
        var remaining = localFiles
        progress("TELEMETRY_ARCHIVE_REMOTE_SYNC_PROGRESS phase=scan localFiles=${localFiles.size} repository=$repository branch=main")
        var consecutiveRefRaces = 0
        var batchNumber = 0
        while (remaining.isNotEmpty()) {
            val snapshot = client.tree(repository, "main")
            val missing = mutableListOf<LocalFile>()
            val verifiedPaths = mutableSetOf<String>()
            for (local in remaining) {
                when (val remoteBlob = snapshot.files[local.remotePath]) {
                    null -> missing += local
                    gitBlobSha1(local.bytes) -> {
                        syncedState.setProperty(local.relative, local.sha256)
                        reconciled++
                        verifiedPaths += local.relative
                    }
                    else -> throw TelemetryArchiveSyncException("Refusing to overwrite a different existing archive file: ${local.remotePath} (blob=$remoteBlob)")
                }
            }
            persistSyncState(syncedStatePath, syncedState)
            remaining = remaining.filterNot { it.relative in verifiedPaths }
            progress("TELEMETRY_ARCHIVE_REMOTE_SYNC_PROGRESS phase=reconciled verified=$reconciled missing=${missing.size} total=${localFiles.size} refRaces=$consecutiveRefRaces")
            if (remaining.isEmpty()) break
            val group = batch(missing).first()
            val appended = client.appendBatch(repository, "main", snapshot, group.map { TelemetryArchiveBatchFile(it.remotePath, it.bytes) })
            if (!appended) {
                consecutiveRefRaces++
                progress("TELEMETRY_ARCHIVE_REMOTE_SYNC_PROGRESS phase=ref-raced retry=$consecutiveRefRaces")
                if (consecutiveRefRaces >= MAX_REF_RETRIES) {
                    throw TelemetryArchiveSyncException("Archive branch kept advancing; retryable sync deferred with ${remaining.size} files remaining")
                }
                continue
            }
            consecutiveRefRaces = 0
            group.forEach { syncedState.setProperty(it.relative, it.sha256) }
            persistSyncState(syncedStatePath, syncedState)
            val committedPaths = group.mapTo(HashSet()) { it.relative }
            remaining = remaining.filterNot { it.relative in committedPaths }
            uploaded += group.size
            batchNumber++
            progress("TELEMETRY_ARCHIVE_REMOTE_SYNC_PROGRESS phase=batch-committed batch=$batchNumber batchSize=${group.size} committed=$uploaded verified=$reconciled total=${localFiles.size}")
        }
        return uploaded
    }

    private fun batch(files: List<LocalFile>): List<List<LocalFile>> {
        val batches = mutableListOf<List<LocalFile>>()
        var group = mutableListOf<LocalFile>()
        var bytes = 0L
        for (file in files) {
            if (group.isNotEmpty() && (group.size >= MAX_BATCH_FILES || bytes + file.bytes.size > MAX_BATCH_BYTES)) {
                batches += group
                group = mutableListOf()
                bytes = 0
            }
            group += file
            bytes += file.bytes.size
        }
        if (group.isNotEmpty()) batches += group
        return batches
    }

    private fun gitBlobSha1(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update("blob ${bytes.size}\u0000".toByteArray(StandardCharsets.UTF_8))
        return digest.digest(bytes).toHex()
    }

    private fun persistSyncState(path: Path, properties: Properties) {
        val temporary = path.resolveSibling("${path.fileName}.tmp-${ProcessHandle.current().pid()}")
        Files.newBufferedWriter(temporary, StandardCharsets.UTF_8).use { properties.store(it, "Telemetry archive remote acknowledgements") }
        try {
            try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private companion object {
        const val MAX_BATCH_FILES = 200
        const val MAX_BATCH_BYTES = 5_000_000
        const val MAX_REF_RETRIES = 8
    }
}

/**
 * Append-only local outbox for requested-metrics-only game contributions and daily snapshots. Files are outside the
 * install tree and diagnostic cleanup roots; no automated pruning is provided.
 * Re-running bootstrap is the retry path after a failed write or app restart.
 */
class DurableTelemetryArchive(
    private val root: Path = TelemetryArchivePath.defaultRoot(),
    channel: String,
    private val clock: Clock = Clock.systemUTC(),
    private val zone: ZoneId = DailySummaryStore.PACIFIC_ZONE,
) {
    private val channelToken = channel.trim().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9-]+"), "-")
        .ifBlank { "unknown" }
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Synchronized
    fun archiveSummary(summary: DailySummary): Boolean = writeSnapshot(snapshot(summary))

    @Synchronized
    fun archiveRecord(record: Record): Boolean = record.toContribution()?.let(::writeContribution) ?: false

    /** One-time/startup backfill from the existing SQLite rows. */
    @Synchronized
    fun archiveRecords(records: Iterable<Record>): Int {
        return records.count(::archiveRecord)
    }

    fun syncPending(remote: TelemetryArchiveOutboxSync): Int = remote.syncPending()

    /** Read the retained daily snapshots and requested-statistics-only per-game contributions. */
    fun readAllSnapshots(): List<DailyTelemetrySnapshot> {
        return readJsonFiles("snapshots", DailyTelemetrySnapshot.serializer())
    }

    fun readAllContributionRevisions(): List<GameTelemetryContribution> =
        readJsonFiles("games", GameTelemetryContribution.serializer())

    /** Current view; previous immutable revisions remain available through readAllContributionRevisions. */
    fun readAllContributions(): List<GameTelemetryContribution> =
        readAllContributionRevisions()
            .groupBy { it.channel to it.sourceTelemetryId }
            .values
            .mapNotNull { versions -> versions.maxByOrNull(GameTelemetryContribution::revision) }

    private fun <T> readJsonFiles(subdirectory: String, serializer: kotlinx.serialization.DeserializationStrategy<T>): List<T> {
        val path = root.resolve(subdirectory)
        if (!Files.isDirectory(path)) return emptyList()
        return runCatching {
            Files.walk(path).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                    .map { file -> runCatching { json.decodeFromString(serializer, Files.readString(file)) }.getOrNull() }
                    .filter { it != null }
                    .map { it!! }
                    .toList()
            }
        }.onFailure { log.warn(it) { "TELEMETRY_ARCHIVE_READ_FAILED root=${root.toAbsolutePath()} retryable=true" } }
            .getOrDefault(emptyList())
    }

    /** Overall rollup derived from the append-only per-game contribution ledger. */
    fun aggregate(): TelemetryAggregate {
        val games = readAllContributions()
        val total = games.size.toLong()
        val real = games.count { it.surrendered != true }.toLong()
        val wins = games.count { it.surrendered != true && it.won }.toLong()
        val seconds = games.sumOf { it.executionSeconds.coerceAtLeast(0) }
        val experience = games.sumOf { it.experience.coerceAtLeast(0).toLong() }
        val timedExperience = games.sumOf { it.timedExperience.coerceAtLeast(0).toLong() }
        return TelemetryAggregate(
            totalGames = total,
            nonSurrenderGames = real,
            totalGameSeconds = seconds,
            wins = wins,
            winRate = if (real == 0L) null else wins.toDouble() / real,
            experience = experience,
            timedExperience = timedExperience,
            experiencePerMinute = if (seconds <= 0L) null else timedExperience * 60.0 / seconds,
        )
    }

    private fun snapshot(summary: DailySummary): DailyTelemetrySnapshot {
        val resetAt = summary.resetAt?.toString()
        val real = summary.realGames.coerceAtLeast(0)
        return DailyTelemetrySnapshot(
            channel = channelToken,
            date = summary.date.toString(),
            epoch = resetAt ?: "initial",
            snapshotAt = clock.instant().toString(),
            resetAt = resetAt,
            totalGames = summary.totalGames.coerceAtLeast(0),
            nonSurrenderGames = real,
            totalGameSeconds = summary.playDurationSeconds.coerceAtLeast(0L),
            wins = summary.wins.coerceAtLeast(0),
            winRate = if (real == 0) null else summary.wins.coerceAtLeast(0).toDouble() / real,
            experience = summary.experience.coerceAtLeast(0),
            timedExperience = summary.timedExperience.coerceAtLeast(0),
            experiencePerMinute = summary.experiencePerMinute,
        )
    }

    private fun writeSnapshot(snapshot: DailyTelemetrySnapshot): Boolean = runCatching {
        val revision = listOf(
            snapshot.channel, snapshot.date, snapshot.epoch, snapshot.totalGames,
            snapshot.nonSurrenderGames, snapshot.totalGameSeconds, snapshot.wins,
            snapshot.experience, snapshot.timedExperience,
        ).joinToString("|")
        val contentHash = sha256(revision)
        val epochHash = sha256(snapshot.epoch).take(16)
        val directory = root.resolve("snapshots").resolve(channelToken).resolve(snapshot.date).resolve(epochHash)
        val target = directory.resolve("$contentHash.json")
        if (Files.exists(target)) {
            val existing = runCatching { json.decodeFromString(DailyTelemetrySnapshot.serializer(), Files.readString(target)) }.getOrNull()
            if (existing != null && existing.sameMetricsAs(snapshot)) return@runCatching false
            throw IllegalStateException("Immutable telemetry snapshot content collision: ${target.fileName}")
        }
        try {
            writeImmutable(directory, contentHash, json.encodeToString(snapshot))
        } catch (error: Exception) {
            // Another app instance may have persisted the same metrics with a
            // different observation timestamp after our initial existence check.
            val existing = if (Files.exists(target)) {
                runCatching { json.decodeFromString(DailyTelemetrySnapshot.serializer(), Files.readString(target)) }.getOrNull()
            } else null
            if (existing != null && existing.sameMetricsAs(snapshot)) false else throw error
        }
    }.onFailure { error -> logArchiveWriteFailure(error, snapshot.date) }.getOrDefault(false)

    private fun DailyTelemetrySnapshot.sameMetricsAs(other: DailyTelemetrySnapshot): Boolean =
        copy(snapshotAt = "") == other.copy(snapshotAt = "")

    private fun writeContribution(contribution: GameTelemetryContribution): Boolean {
        return try {
            val idPart = sha256(contribution.sourceTelemetryId).take(32)
            val directory = root.resolve("games").resolve(channelToken).resolve(idPart)
            val existing = readContributionRevisions(directory)
            val latest = existing.maxByOrNull(GameTelemetryContribution::revision)
            if (latest != null && latest.sameMetricsAs(contribution)) {
                false
            } else {
                val revision = (existing.maxOfOrNull(GameTelemetryContribution::revision) ?: 0) + 1
                val revised = contribution.copy(revision = revision)
                val contentHash = sha256(json.encodeToString(revised.copy(revision = 0))).take(24)
                writeImmutable(directory, "record-$idPart-rev-$revision-$contentHash", json.encodeToString(revised))
            }
        } catch (error: Exception) {
            logArchiveWriteFailure(error, contribution.date)
            false
        }
    }

    private fun readContributionRevisions(directory: Path): List<GameTelemetryContribution> {
        if (!Files.isDirectory(directory)) return emptyList()
        return Files.list(directory).use { files ->
            files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                .map { file -> runCatching { json.decodeFromString(GameTelemetryContribution.serializer(), Files.readString(file)) }.getOrNull() }
                .filter { it != null }
                .map { it!! }
                .toList()
        }
    }

    private fun GameTelemetryContribution.sameMetricsAs(other: GameTelemetryContribution): Boolean =
        copy(revision = 0) == other.copy(revision = 0)

    private fun writeImmutable(directory: Path, fileStem: String, body: String): Boolean {
        Files.createDirectories(directory)
        val target = directory.resolve("$fileStem.json")
        val bytes = (body + "\n").toByteArray(StandardCharsets.UTF_8)
        if (Files.exists(target)) {
            if (Files.readAllBytes(target).contentEquals(bytes)) return false
            throw IllegalStateException("Immutable telemetry archive content collision: ${target.fileName}")
        }
        val temporary = directory.resolve(".$fileStem.tmp-${ProcessHandle.current().pid()}")
        Files.write(temporary, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        java.nio.channels.FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }
        return try {
            try { Files.move(temporary, target) } catch (_: java.nio.file.FileAlreadyExistsException) {
                Files.deleteIfExists(temporary)
                if (Files.readAllBytes(target).contentEquals(bytes)) return false
                throw IllegalStateException("Immutable telemetry archive content collision: ${target.fileName}")
            }
            true
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun Record.toContribution(): GameTelemetryContribution? {
        val end = endTime ?: return null
        val stableTelemetryId = telemetryId ?: return null
        val seconds = GameExecutionTelemetry.executionDurationSeconds(startTime, end) ?: 0L
        val experienceValue = experience?.coerceAtLeast(0) ?: 0
        return GameTelemetryContribution(
            channel = channelToken,
            sourceRecordId = id,
            sourceTelemetryId = stableTelemetryId,
            date = end.toPacificInstantFromStoredRecord().atZone(zone).toLocalDate().toString(),
            strategy = strategyName,
            surrendered = surrendered,
            won = result == true,
            executionSeconds = seconds,
            experience = experienceValue,
            timedExperience = if (seconds > 0L) experienceValue else 0,
        )
    }

    private fun logArchiveWriteFailure(error: Throwable, date: String) {
        log.error(error) {
            "TELEMETRY_ARCHIVE_WRITE_FAILED date=$date channel=$channelToken " +
                "root=${root.toAbsolutePath()} retryable=true source=runtime-db-or-summary"
        }
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .toHex()

}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

object DurableTelemetryArchiveService {
    private val archive by lazy {
        DurableTelemetryArchive(
            channel = club.xiaojiawei.hsscriptbase.const.BuildInfo.RELEASE_CHANNEL,
        )
    }
    private val syncExecutor by lazy {
        Executors.newSingleThreadExecutor { task -> Thread(task, "telemetry-archive-sync").apply { isDaemon = true } }
    }
    private val outboxSync by lazy { TelemetryArchiveOutboxSync(TelemetryArchivePath.defaultRoot()) }

    fun archiveSummary(summary: DailySummary) {
        val wrote = archive.archiveSummary(summary)
        logArchiveStatus(if (wrote) "stored" else "already-present", summary.date)
        requestRemoteSync()
    }

    fun archiveRecords(records: Iterable<Record>) {
        val written = archive.archiveRecords(records)
        logArchiveStatus(if (written > 0) "backfilled" else "current", null)
    }

    fun archiveSummaries(summaries: Iterable<DailySummary>) {
        val written = summaries.count(archive::archiveSummary)
        logArchiveStatus(if (written > 0) "summaries-stored" else "summaries-current", null)
        requestRemoteSync()
    }

    fun archiveRecord(record: Record) {
        val wrote = archive.archiveRecord(record)
        val date = record.endTime?.atZone(ZONE_OFFSET)?.withZoneSameInstant(DailySummaryStore.PACIFIC_ZONE)?.toLocalDate()
        logArchiveStatus(if (wrote) "game-stored" else "game-already-present", date)
    }

    private fun requestRemoteSync() {
        syncExecutor.execute {
            runCatching { archive.syncPending(outboxSync) }
                .onSuccess { count -> if (count > 0) log.info { "TELEMETRY_ARCHIVE_REMOTE_SYNC status=uploaded files=$count repository=${outboxSyncRepository()} branch=main" } }
                .onFailure { error -> log.warn(error) {
                    "TELEMETRY_ARCHIVE_REMOTE_SYNC status=pending repository=${outboxSyncRepository()} " +
                        "branch=main retryable=next-start-or-update localOutboxRetained=true"
                } }
        }
    }

    private fun outboxSyncRepository(): String = System.getenv("HS_SCRIPT_TELEMETRY_ARCHIVE_REPO")
        ?.takeIf(String::isNotBlank) ?: "HaozhanSun/Hearthstone-Telemetry-Archive"

    private fun logArchiveStatus(status: String, date: LocalDate?) {
        val path = TelemetryArchivePath.defaultRoot().toAbsolutePath()
        log.info {
            "TELEMETRY_ARCHIVE status=$status date=${date ?: "all"} path=$path " +
                "retention=append-only minimumYears=2 remoteSync=HaozhanSun/Hearthstone-Telemetry-Archive-main " +
                "retryable=next-start-or-new-record"
        }
    }
}
