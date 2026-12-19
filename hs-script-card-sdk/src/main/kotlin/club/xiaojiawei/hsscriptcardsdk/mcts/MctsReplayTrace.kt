package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptcardsdk.bean.Action
import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptcardsdk.bean.War
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Durable, machine-readable evidence for MCTS decisions.
 *
 * This is deliberately separate from the normal application log.  Every
 * record contains a live/simulated state snapshot, the candidate/action
 * details supplied by the caller, and a reason.  It is best-effort: an IO
 * failure is reported but can never make a card action fail.
 */
object MctsReplayTrace {
    const val DEFAULT_DIRECTORY = "log/mcts-replay"
    const val MAX_RETAINED_GAMES = 50

    private val lock = Any()
    private val nextSequence = ConcurrentHashMap<String, Long>()
    private val writeFailureBackoff = ConcurrentHashMap<String, Long>()
    private val betaFailureRetryNanos = TimeUnit.SECONDS.toNanos(60)
    private var fallbackGameKey = "session-${System.currentTimeMillis()}"
    @Volatile
    private var visualSnapshotter: ((War, String, Int, String?, String, String) -> String?)? = null
    @Volatile
    private var visualBridgeLookupAttempted = false
    @Volatile
    private var terminalEvidenceProbe: ((War) -> ControllerTerminalEvidence?)? = null
    @Volatile
    private var actionConfirmationProbe: ((String, String, Long) -> Boolean)? = null

    /** Stable fields shared by dispatch and outcome records for one chosen root action. */
    fun actionOutcomeDetails(node: MonteCarloTreeNode, outcome: String): Map<String, Any?> =
        actionOutcomeDetails(listOf(node), node.applyAction, outcome)

    /**
     * Action outcome evidence must follow the action that will actually be
     * dispatched. A live-scan fallback can replace an empty/EndTurn search
     * result, so the search path may be empty or may describe a different
     * action. Only attach the MCTS decision identity when its root action is
     * the exact action selected by the controller.
     */
    fun actionOutcomeDetails(
        path: List<MonteCarloTreeNode>,
        selectedAction: Action,
        outcome: String,
    ): Map<String, Any?> {
        val selectedNode = path.firstOrNull()?.takeIf { it.applyAction === selectedAction }
        return linkedMapOf(
            "decisionId" to selectedNode?.rootDecisionId,
            "outcome" to outcome,
            "creatorCardId" to selectedAction.creator?.cardId,
            "creatorEntityId" to selectedAction.creator?.entityId,
            "selectionSource" to if (selectedNode == null) "LIVE_FALLBACK" else "MCTS_PATH",
        )
    }

    /**
     * Optional app-layer bridge for visual evidence. The card SDK cannot
     * depend on the desktop app, so the app registers its Robot-backed
     * implementation at the strategy boundary. Offline SDK tests simply use
     * the no-op default.
     */
    fun installVisualSnapshotter(
        snapshotter: (War, String, Int, String?, String, String) -> String?,
    ) {
        visualSnapshotter = snapshotter
    }

    /** Optional read-only app bridge for current-game terminal evidence. */
    fun installTerminalEvidenceProbe(probe: (War) -> ControllerTerminalEvidence?) {
        terminalEvidenceProbe = probe
    }

    fun controllerTerminalEvidence(war: War): ControllerTerminalEvidence? = runCatching {
        ensureAppVisualBridge()
        terminalEvidenceProbe?.invoke(war)
    }.getOrNull()

    /** App-layer bridge for fresh authoritative Power.log action evidence. */
    fun installActionConfirmationProbe(probe: (String, String, Long) -> Boolean) {
        actionConfirmationProbe = probe
    }

    fun hasAuthoritativeActionConfirmation(entityId: String, actionType: String, since: Long): Boolean =
        runCatching {
            ensureAppVisualBridge()
            actionConfirmationProbe?.invoke(entityId, actionType, since) == true
        }.onFailure { error ->
            log.debug { "MCTS Power.log action probe unavailable: ${error.javaClass.simpleName}" }
        }.getOrDefault(false)

    fun captureActionSnapshot(
        war: War,
        stage: String,
        step: Int,
        phase: String?,
        action: String,
        confirmation: String,
    ): String? = runCatching {
        ensureAppVisualBridge()
        visualSnapshotter?.invoke(war, stage, step, phase, action, confirmation)
    }.onFailure { error ->
        log.warn(error) { "MCTS动作截图桥接失败 stage=$stage step=$step" }
    }.getOrNull()

    /**
     * Resolve the optional desktop implementation lazily. The card SDK must
     * remain usable in headless/offline tests and cannot depend on hs-script-
     * app, while the app classloader contains this object at runtime.
     */
    private fun ensureAppVisualBridge() {
        if (visualSnapshotter != null || visualBridgeLookupAttempted) return
        synchronized(this) {
            if (visualSnapshotter != null || visualBridgeLookupAttempted) return
            visualBridgeLookupAttempted = true
            runCatching {
                val type = Class.forName("club.xiaojiawei.hsscript.utils.MctsRoundScreenshot")
                val instance = type.getField("INSTANCE").get(null)
                type.getMethod("ensureActionCaptureInstalled").invoke(instance)
            }.onFailure { error ->
                log.debug { "MCTS动作截图桥接不可用：${error.javaClass.simpleName}" }
            }
        }
    }

    fun record(
        war: War,
        event: String,
        reason: String,
        details: Map<String, Any?> = emptyMap(),
        rootDirectory: File? = null,
    ): Path? {
        return synchronized(lock) {
            val channel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL)
            val channelStorage = channel in setOf("stable", "beta", "release-candidate")
            val artifactRoot = System.getProperty("hs.script.artifact-root")
            if (channelStorage && System.getProperty("hs.script.artifact-storage.disabled") == "true") return@synchronized null
            if (channelStorage && !artifactRoot.isNullOrBlank() && !hasArtifactReserve(File(artifactRoot))) {
                return@synchronized null
            }
            runCatching {
                val directory = gameDirectory(war, rootDirectory)
                val key = directory.absolutePath
                val now = System.nanoTime()
                val retryAt = writeFailureBackoff[key]
                if (channelStorage && retryAt != null && now - retryAt < 0L) return@synchronized null
                val sequence = (nextSequence[key] ?: 0L) + 1L
                nextSequence[key] = sequence
                val record = linkedMapOf<String, Any?>(
                    "schemaVersion" to 1,
                    "timestamp" to Instant.now().toString(),
                    "sequence" to sequence,
                    "event" to event,
                    "reason" to reason,
                    "gameId" to gameId(war),
                    "gameStartTime" to war.startTime,
                    "warTurn" to war.warTurn,
                    "playerTurn" to war.me.turn,
                    "isMyTurn" to war.isMyTurn,
                    "phase" to war.currentPhase.name,
                    "step" to war.currentTurnStep?.name,
                    "state" to snapshot(war),
                    "details" to details,
                )
                val file = directory.resolve("decisions.jsonl").toPath()
                Files.writeString(
                    file,
                    jsonValue(record) + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND,
                )
                if (channelStorage) writeFailureBackoff.remove(key)
                file
            }.onFailure { error ->
                if (channelStorage) {
                    val key = runCatching { gameDirectory(war, rootDirectory).absolutePath }.getOrNull()
                    if (key != null) {
                        val retryAt = System.nanoTime() + betaFailureRetryNanos
                        val previous = writeFailureBackoff.put(key, retryAt)
                        if (previous == null || System.nanoTime() - previous >= 0L) {
                            log.warn { "MCTS回放记录写入失败；channel=${channel}将暂停重试60秒 event=$event reason=$reason error=${error.javaClass.simpleName}" }
                        }
                    }
                } else {
                    log.warn(error) { "MCTS回放记录失败 event=$event reason=$reason" }
                }
            }.getOrNull()
        }
    }

    private fun hasArtifactReserve(directory: File): Boolean {
        var existing = directory
        while (!existing.exists() && existing.parentFile != null) existing = existing.parentFile
        val usable = runCatching { Files.getFileStore(existing.toPath()).usableSpace }.getOrDefault(0L)
        return usable >= 5L * 1024L * 1024L * 1024L
    }

    /** Returns the durable directory for one game and applies 50-game FIFO. */
    fun gameDirectory(war: War, rootDirectory: File? = null): File {
        val root = rootDirectory ?: File(System.getProperty("hs.script.mcts-replay.dir", DEFAULT_DIRECTORY))
        if (!root.exists()) root.mkdirs()
        val directory = File(root, "game-${safeGameKey(war)}")
        if (!directory.exists()) directory.mkdirs()
        pruneGames(root)
        return directory
    }

    fun snapshot(war: War): Map<String, Any?> = linkedMapOf(
        "myMana" to war.me.usableResource,
        "myResources" to war.me.resources,
        "myUsedResources" to war.me.usedResources,
        "hand" to war.me.handArea.cards.map(::cardSnapshot),
        "board" to war.me.playArea.cards.map(::cardSnapshot),
        "hero" to war.me.playArea.hero?.let(::cardSnapshot),
        "weapon" to war.me.playArea.weapon?.let(::cardSnapshot),
        "power" to war.me.playArea.power?.let(::cardSnapshot),
        "locations" to war.me.playArea.cards.filter { it.cardType === CardTypeEnum.LOCATION }.map(::cardSnapshot),
        "rivalBoard" to war.rival.playArea.cards.map(::cardSnapshot),
        "rivalHero" to war.rival.playArea.hero?.let(::cardSnapshot),
        "rivalWeapon" to war.rival.playArea.weapon?.let(::cardSnapshot),
        "boardSlotsUsed" to war.me.playArea.cards.size,
        "boardSlotsFree" to (war.me.playArea.maxSize - war.me.playArea.cards.size).coerceAtLeast(0),
    )

    private fun pruneGames(root: File) {
        val games = root.listFiles { file -> file.isDirectory && file.name.startsWith("game-") }
            ?.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            ?: return
        games.dropLast(MAX_RETAINED_GAMES).forEach { old ->
            runCatching { old.deleteRecursively() }
                .onFailure { error -> log.warn(error) { "MCTS回放旧局清理失败 path=${old.absolutePath}" } }
        }
    }

    private fun gameId(war: War): String =
        war.me.gameId.takeIf { it.isNotBlank() }
            ?: war.firstPlayerGameId.takeIf { it.isNotBlank() }
            ?: war.me.playerId.takeIf { it.isNotBlank() }
            ?: "unknown"

    private fun safeGameKey(war: War): String {
        val id = gameId(war)
        val time = war.startTime.takeIf { it > 0L }?.toString() ?: "session"
        val raw = if (id == "unknown" && time == "session") fallbackGameKey else "$id-$time"
        return raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    private fun cardSnapshot(card: Card): Map<String, Any?> = linkedMapOf(
        "entityId" to card.entityId,
        "cardId" to card.cardId,
        "name" to card.entityName,
        "cost" to card.cost,
        "attack" to card.atc,
        "health" to card.health,
        "durability" to card.durability,
        "damage" to card.damage,
        "remainingDurability" to if (card.cardType === CardTypeEnum.WEAPON) {
            (card.durability - card.damage).coerceAtLeast(0)
        } else {
            null
        },
        "type" to card.cardType.name,
        "exhausted" to card.isExhausted,
        "uncertain" to card.isUncertain,
    )

    private fun jsonValue(value: Any?): String = when (value) {
        null -> "null"
        is Number, is Boolean -> value.toString()
        is String -> jsonString(value)
        is Map<*, *> -> value.entries.joinToString(prefix = "{", postfix = "}") { (key, item) ->
            "${jsonString(key.toString())}:${jsonValue(item)}"
        }
        is Iterable<*> -> value.joinToString(prefix = "[", postfix = "]") { jsonValue(it) }
        else -> jsonString(value.toString())
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        value.forEach { character ->
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(character)
            }
        }
        append('"')
    }
}
