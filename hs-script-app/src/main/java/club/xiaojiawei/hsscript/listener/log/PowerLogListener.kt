package club.xiaojiawei.hsscript.listener.log

import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.bean.DiskLogFile
import club.xiaojiawei.hsscript.consts.GAME_WAR_LOG_NAME
import club.xiaojiawei.hsscript.core.Core
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.status.BetaScreenRecoveryService
import club.xiaojiawei.hsscript.status.E2ETrace
import club.xiaojiawei.hsscript.status.LifecycleTrace
import club.xiaojiawei.hsscript.status.PauseStatus
import club.xiaojiawei.hsscript.status.PowerLogSessionBindingPolicy
import club.xiaojiawei.hsscript.status.RuntimeFaultBackoff
import club.xiaojiawei.hsscript.status.ScriptStatus
import club.xiaojiawei.hsscript.status.FreshPostResultDestinationPolicy
import club.xiaojiawei.hsscript.status.surrender.CurrentGamePowerLogTerminalTracker
import club.xiaojiawei.hsscript.status.surrender.CurrentGameSurrenderTerminalEvidence
import club.xiaojiawei.hsscript.status.surrender.CurrentGameTerminalReconciler
import club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
import club.xiaojiawei.hsscript.status.surrender.PowerLogTerminalTailReader
import club.xiaojiawei.hsscript.strategy.AbstractPhaseStrategy
import club.xiaojiawei.hsscript.strategy.DeckStrategyActuator
import club.xiaojiawei.hsscript.strategy.phase.ReplaceCardPhaseStrategy
import club.xiaojiawei.hsscript.utils.PowerLogUtil
import club.xiaojiawei.hsscript.utils.SystemUtil
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.enums.GameLogModeEnum
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.enums.StepEnum
import club.xiaojiawei.hsscriptbase.enums.WarPhaseEnum
import club.xiaojiawei.hsscriptcardsdk.status.WAR
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 对局日志监听器
 * @author 肖嘉威
 * @date 2023/7/5 20:40
 */
object PowerLogListener :
    AbstractLogListener(GAME_WAR_LOG_NAME, 0, 50L, TimeUnit.MILLISECONDS) {

    private val war = WAR

    /** Bounds transient parser faults so one malformed Power.log line cannot kill the listener. */
    private val resolveFaultBackoff = RuntimeFaultBackoff()

    /** True while an E2E watchdog restart is rebuilding the live game model. */
    @Volatile
    var replayingExistingLog: Boolean = false

    /** True only while reconstructing the latest unfinished game in the attached current-session log. */
    @Volatile
    private var replayingVerifiedCurrentSessionGame: Boolean = false

    /**
     * A Power.log result block contains a tail of repeated state/event lines
     * after FINAL_GAMEOVER.  WarEx.reset() intentionally returns the model to
     * FILL_DECK, so without a fence those stale lines are interpreted as the
     * beginning of a new game and can repeatedly announce phase transitions.
     * Only a real CREATE_GAME line is allowed to open the next game.
     */
    @Volatile
    private var terminalTailFence = false
    private val currentGamePowerLogTerminalTracker = CurrentGamePowerLogTerminalTracker()
    private val terminalResultRecoveryAttempted = AtomicBoolean(false)
    private val terminalQueueEvidenceCleared = AtomicBoolean(false)
    @Volatile
    private var currentGameResultHandled = false
    @Volatile
    private var terminalInputFenceSupersededByNewQueue = false
    @Volatile
    private var latestObservedCreateGameTimestamp: String? = null
    private val currentGameTerminalReconciler = CurrentGameTerminalReconciler(
        tracker = currentGamePowerLogTerminalTracker,
        onAccepted = { evidence ->
            ReplaceCardPhaseStrategy.onAuthoritativeTerminalProofAccepted()
            GameUtil.onLateCurrentGameTerminalProofAccepted(evidence)
        },
    )
    @Volatile
    private var currentGameTerminalEvidencePosition: Long? = null

    /** True only when this CREATE_GAME has terminal PLAYSTATE and complete-game markers. */
    fun hasCurrentGameCompleteTerminalPowerLogEvidence(): Boolean =
        currentGamePowerLogTerminalTracker.hasCompleteTerminalEvidence()

    fun isCurrentGameTerminalCleanupPending(): Boolean =
        BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta" &&
            hasCurrentGameCompleteTerminalPowerLogEvidence() &&
            !currentGameResultHandled

    fun hasCurrentGameTerminalInputFence(): Boolean =
        hasCurrentGameTerminalInputFenceForChannel(BuildInfo.RELEASE_CHANNEL)

    internal fun hasCurrentGameTerminalInputFenceForTest(channel: String): Boolean =
        hasCurrentGameTerminalInputFenceForChannel(channel)

    private fun hasCurrentGameTerminalInputFenceForChannel(channel: String): Boolean =
        BuildChannel.identityToken(channel) == "beta" &&
            hasCurrentGameCompleteTerminalPowerLogEvidence() &&
            !terminalInputFenceSupersededByNewQueue

    fun markNewMatchmakingInputAfterTerminalResult() {
        if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta" &&
            hasCurrentGameCompleteTerminalPowerLogEvidence()
        ) {
            terminalInputFenceSupersededByNewQueue = true
        }
    }

    /**
     * A fresh, authorized deck or queue screen completes the visual half of
     * terminal recovery. Release only the queue-input fence; stale Power.log
     * tail parsing remains fenced until the next CREATE_GAME.
     */
    fun confirmCurrentGameTerminalDestination(
        screenKind: String,
        confidence: Int,
        freshCaptureAuthorized: Boolean,
        resultPageEvidenceVisible: Boolean,
    ): Boolean = confirmCurrentGameTerminalDestinationForChannel(
        screenKind = screenKind,
        confidence = confidence,
        freshCaptureAuthorized = freshCaptureAuthorized,
        resultPageEvidenceVisible = resultPageEvidenceVisible,
        channel = BuildInfo.RELEASE_CHANNEL,
    )

    internal fun confirmCurrentGameTerminalDestinationForTest(
        screenKind: String,
        confidence: Int,
        freshCaptureAuthorized: Boolean,
        resultPageEvidenceVisible: Boolean,
        channel: String,
    ): Boolean = confirmCurrentGameTerminalDestinationForChannel(
        screenKind = screenKind,
        confidence = confidence,
        freshCaptureAuthorized = freshCaptureAuthorized,
        resultPageEvidenceVisible = resultPageEvidenceVisible,
        channel = channel,
    )

    private fun confirmCurrentGameTerminalDestinationForChannel(
        screenKind: String,
        confidence: Int,
        freshCaptureAuthorized: Boolean,
        resultPageEvidenceVisible: Boolean,
        channel: String,
    ): Boolean {
        if (BuildChannel.identityToken(channel) != "beta") return true
        if (!FreshPostResultDestinationPolicy.isConfirmed(
                screenKind, confidence, freshCaptureAuthorized, resultPageEvidenceVisible,
            )
        ) {
            return false
        }
        if (!currentGamePowerLogTerminalTracker.hasCompleteTerminalEvidence()) return true
        if (WarEx.inWar || MandatoryRankSurrenderGuard.isPending() ||
            MandatoryRankSurrenderGuard.isTerminalCleanupPending()
        ) return false
        if (!terminalInputFenceSupersededByNewQueue) {
            terminalInputFenceSupersededByNewQueue = true
            log.info {
                "BETA_TERMINAL_INPUT_FENCE_RELEASED evidence=fresh-authorized-$screenKind " +
                    "confidence=$confidence rankPreflight=POST_MULLIGAN stalePowerLogTail=FENCED " +
                    "queueInputAllowed=true"
            }
        }
        return true
    }

    internal fun resetTerminalInputFenceForTest() {
        currentGamePowerLogTerminalTracker.reset()
        terminalInputFenceSupersededByNewQueue = false
        currentGameResultHandled = false
        latestObservedCreateGameTimestamp = null
        terminalQueueEvidenceCleared.set(false)
    }

    fun markCurrentGameResultHandled() {
        currentGameResultHandled = true
        // Result handling is the authoritative end of the previous queue
        // attempt. A stale SEARCHING observation or click intent must not
        // suppress the idle watchdog on the newly visible deck screen.
        // Preserve a genuinely fresh SEARCHING capture: terminal-result
        // bookkeeping must not veto an already active new queue. Only clear
        // the historical click intent when no current queue screen has been
        // observed in the bounded lifecycle window.
        if (!LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
            terminalQueueEvidenceCleared.compareAndSet(false, true)
        ) {
            LifecycleTrace.clearActiveMatchmakingScreenObserved("current-game-result-handled")
        } else if (LifecycleTrace.hasRecentActiveMatchmakingScreen()) {
            log.info {
                "MATCHMAKING_EVIDENCE_PRESERVED reason=current-search-screen-observed " +
                    "terminal-result-handled=true"
            }
        }
    }

    fun currentGameTerminalForVerifiedLocalPlayer(): E2ETrace.PowerLogTerminal? {
        if (!currentGamePowerLogTerminalTracker.hasCompleteTerminalEvidence()) return null
        // WarEx.reset() intentionally clears the player IDs while the result
        // overlay is still visible. Prefer the CREATE_GAME-scoped local
        // entity/outcome latch opened by the verified mulligan boundary; the
        // dynamic WAR IDs are only a fallback while the phase model is live.
        val latchedEvidence = currentGamePowerLogTerminalTracker.currentGameTerminalForStableLocalPlayer()
        val evidence = latchedEvidence
            ?: currentGamePowerLogTerminalTracker.currentGameSurrenderEvidence(
                WarEx.war.me.gameId,
                WarEx.war.rival.gameId,
            )
            ?: return null
        if (latchedEvidence != null) {
            log.debug {
                "POWER_LOG_TERMINAL_PROOF source=CREATE_GAME_SCOPED_LOCAL_LATCH " +
                    "gameIdentity=${evidence.gameIdentity} ownEntity=${evidence.ownEntityId} " +
                    "ownPlayState=${evidence.ownPlayState} complete=${evidence.complete}"
            }
        }
        return when (evidence.ownPlayState) {
            "WON" -> E2ETrace.PowerLogTerminal.WON
            "LOST" -> E2ETrace.PowerLogTerminal.LOST
            "CONCEDED" -> E2ETrace.PowerLogTerminal.CONCEDED
            else -> null
        }
    }

    /** Complete current-game terminal markers plus a locally verified outcome, never a stale phase latch alone. */
    /** Read-only telemetry evidence. Require the live WAR and its verified local entity to agree. */
    internal fun controllerTerminalEvidence(war: club.xiaojiawei.hsscriptcardsdk.bean.War):
        club.xiaojiawei.hsscriptcardsdk.mcts.ControllerTerminalEvidence? {
        if (WarEx.war !== war || war.startTime <= 0L) return null
        val evidence = currentGamePowerLogTerminalTracker.currentGameTerminalForStableLocalPlayer() ?: return null
        if (!evidence.complete || !evidence.finalGameOver || evidence.ownEntityId != war.me.gameId) return null
        val outcome = evidence.ownPlayState?.takeIf { it in setOf("WON", "LOST", "CONCEDED") } ?: return null
        return club.xiaojiawei.hsscriptcardsdk.mcts.ControllerTerminalEvidence(evidence.gameIdentity, outcome)
    }

    fun hasVerifiedCurrentGameTerminalOutcome(): Boolean =
        hasCurrentGameCompleteTerminalPowerLogEvidence() && currentGameTerminalForVerifiedLocalPlayer() != null

    /** Recover one missed live result callback from a complete current-game terminal tail. */
    @Synchronized
    fun reconcileStaleTerminalResultForBeta(): Boolean {
        if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) != "beta" ||
            WarEx.inWar || WarEx.war.currentPhase != WarPhaseEnum.FILL_DECK ||
            !isCurrentGameTerminalCleanupPending()
        ) return false
        val terminal = currentGameTerminalForVerifiedLocalPlayer()
        if (terminal == null) {
            if (terminalResultRecoveryAttempted.compareAndSet(false, true)) {
                log.warn {
                    "BETA_TERMINAL_RESULT_RECONCILIATION_SKIPPED reason=local-owner-terminal-unverified " +
                        "phase=${WarEx.war.currentPhase} inWar=${WarEx.inWar}"
                }
            }
            return false
        }
        if (!terminalResultRecoveryAttempted.compareAndSet(false, true)) return false
        log.warn {
            "BETA_TERMINAL_RESULT_RECONCILIATION source=current-game-power-log " +
                "phase=${WarEx.war.currentPhase} terminal=$terminal action=bounded-result-cleanup"
        }
        WarEx.war.currentPhase = WarPhaseEnum.GAME_OVER
        WarEx.war.currentTurnStep = StepEnum.FINAL_GAMEOVER
        club.xiaojiawei.hsscript.strategy.phase.GameOverPhaseStrategy.reconcileFromTerminalWatchdog()
        return true
    }

    /** Identity and owner states from the current live CREATE_GAME segment. */
    fun currentGameSurrenderIdentity(ownEntityId: String): String? =
        currentGamePowerLogTerminalTracker.currentGameIdentity(ownEntityId)

    /**
     * Bind local ownership only after the phase parser has independently
     * classified this entity as our current-game Mulligan INPUT. This gives
     * terminal proof a stable local account bridge when WAR's player id is
     * blank after a fast concession.
     */
    fun bindVerifiedLocalMulliganEntity(entityId: String): String? {
        val identity = currentGamePowerLogTerminalTracker.bindVerifiedLocalEntity(entityId)
        if (identity != null) {
            log.info {
                "POWER_LOG_LOCAL_ENTITY_LATCH_BOUND source=verified-current-game-mulligan-input " +
                    "gameIdentity=$identity ownEntity=$entityId"
            }
        }
        return identity
    }

    fun currentGameSurrenderTerminalEvidence(
        ownEntityId: String,
        opponentEntityId: String?,
    ): CurrentGameSurrenderTerminalEvidence? =
        currentGamePowerLogTerminalTracker.currentGameSurrenderEvidence(ownEntityId, opponentEntityId)

    /** Observe raw lines consumed by a phase handler's bounded tail reader. */
    fun observeCurrentGameTerminalEvidenceLine(line: String) {
        if (line.contains("CREATE_GAME")) {
            val timestamp = Regex("^D\\s+(\\d{2}:\\d{2}:\\d{2}\\.\\d+)").find(line)?.groupValues?.get(1)
            if (timestamp == null || timestamp != latestObservedCreateGameTimestamp) {
                latestObservedCreateGameTimestamp = timestamp
                currentGameResultHandled = false
                terminalInputFenceSupersededByNewQueue = false
                terminalResultRecoveryAttempted.set(false)
                terminalQueueEvidenceCleared.set(false)
                LifecycleTrace.clearActiveMatchmakingScreenObserved("new-create-game")
                BetaScreenRecoveryService.onCurrentGameSessionBound("power-log-create-game")
            }
        }
        currentGamePowerLogTerminalTracker.observeLine(
            line,
            currentSessionEvidence = !replayingExistingLog || replayingVerifiedCurrentSessionGame,
        )
        if (currentGamePowerLogTerminalTracker.hasCompleteTerminalEvidence() &&
            terminalQueueEvidenceCleared.compareAndSet(false, true)
        ) {
            LifecycleTrace.clearActiveMatchmakingScreenObserved("current-game-terminal-evidence")
        }
        reconcileLateMandatoryRankSurrenderTerminalProof()
        currentGameTerminalEvidencePosition = logFile?.getPosition() ?: currentGameTerminalEvidencePosition
    }

    /**
     * GAME_OVER can race the final STATE=COMPLETE tail. Reconcile it at the
     * point where the verified current-session tracker becomes complete so a
     * result-page worker does not retain the stale SURRENDER_REQUIRED barrier.
     */
    private fun reconcileLateMandatoryRankSurrenderTerminalProof() {
        if (!MandatoryRankSurrenderGuard.isPending() ||
            !currentGamePowerLogTerminalTracker.hasCompleteTerminalEvidence()
        ) return
        val evidence = currentGameTerminalReconciler.reconcile(
            WarEx.war.me.gameId,
            WarEx.war.rival.gameId,
        ) ?: return
        log.info {
            "RANK_SURRENDER_TERMINAL_RECONCILED source=late-current-session-tail " +
                "barrier=cleared terminalUiCleanup=pending " +
                "gameIdentity=${evidence.gameIdentity} ownPlayState=${evidence.ownPlayState} " +
                "ownConceded=${evidence.ownConceded} capabilityIssued=true"
        }
    }

    /**
     * The phase parser can stop at PLAYSTATE/FINAL_GAMEOVER while GameOver is
     * already running. Drain only the unread tail from this verified bound log
     * before the result path moves the shared cursor to EOF.
     */
    @Synchronized
    internal fun drainCurrentGameTerminalEvidence(
        maxLines: Int = 256,
        timeoutNanos: Long = TimeUnit.MILLISECONDS.toNanos(100),
    ): PowerLogTerminalTailReader.Result? {
        val boundLog = logFile ?: return null
        if (currentGamePowerLogTerminalTracker.hasCompleteTerminalEvidence()) {
            reconcileLateMandatoryRankSurrenderTerminalProof()
            return PowerLogTerminalTailReader.Result(PowerLogTerminalTailReader.StopReason.COMPLETE, 0)
        }
        val startPosition = currentGameTerminalEvidencePosition ?: boundLog.getPosition()
        val path = boundLog.path()
        return runCatching {
            DiskLogFile(path).use { tail ->
                tail.seek(startPosition)
                val result = PowerLogTerminalTailReader.observeUntilComplete(
                    file = tail,
                    maxLines = maxLines,
                    deadlineNanos = System.nanoTime() + timeoutNanos,
                    observeLine = { line ->
                        currentGamePowerLogTerminalTracker.observeLine(
                            line,
                            currentSessionEvidence = !replayingExistingLog || replayingVerifiedCurrentSessionGame,
                        )
                        reconcileLateMandatoryRankSurrenderTerminalProof()
                    },
                )
                currentGameTerminalEvidencePosition = tail.getPosition()
                log.info {
                    "POWER_LOG_TERMINAL_EVIDENCE_DRAIN result=${result.stopReason} " +
                        "lines=${result.linesRead} from=$startPosition to=${tail.getPosition()} path=$path"
                }
                result
            }
        }.getOrElse { error ->
            log.warn(error) {
                "POWER_LOG_TERMINAL_EVIDENCE_DRAIN_FAILED from=$startPosition path=$path"
            }
            null
        }
    }

    private const val RESERVE_SIZE_B = 4 * 1024 * 1024
    private const val ACTIVE_GAME_SCAN_CHUNK_B = 4 * 1024 * 1024
    private const val ACTIVE_GAME_SCAN_MAX_B = 128 * 1024 * 1024

    /**
     * Retry a late disk-log attach when startup crossed the listener's initial
     * wait window. The caller must first verify that this is the current game
     * session's readable, non-empty Power.log; replay remains state-only.
     */
    @Synchronized
    fun bindCurrentSessionIfAvailable(): Boolean {
        if (ScriptStatus.gameLogMode != GameLogModeEnum.DISK) return false
        val pid = GameUtil.findGameProcessIdForDiagnostics() ?: return false
        val processStartedAt = runCatching { GameUtil.findProcessStartedAtForDiagnostics(pid) }.getOrNull()
        val latestPowerLog = GameUtil.getLatestLogDir()
            ?.resolve(GAME_WAR_LOG_NAME)
            ?.takeIf {
                it.isFile && it.canRead() && PowerLogSessionBindingPolicy.isSessionFileForProcess(
                    powerLogPath = it.absolutePath,
                    gameLogsRoot = it.parentFile?.parent,
                    lastModifiedMs = it.lastModified(),
                    processStartedAtMs = processStartedAt,
                )
            }
            ?: return false
        val currentPath = logFile?.path()?.let { File(it).absoluteFile.normalize().path }
        val latestPath = latestPowerLog.absoluteFile.normalize().path
        if (currentPath == latestPath) return true

        log.warn {
            "POWER_LOG_LATE_BIND_REQUEST current=${currentPath ?: "none"} " +
                "latest=$latestPath length=${latestPowerLog.length()} pid=$pid " +
                "reason=current-process-session-file-verified"
        }
        // listen() serializes with the poller, rotates an active listener, and
        // applies the normal replay/reset semantics. Empty files attach but do
        // not count as session progress or as game evidence.
        listen()
        return logFile?.path()?.let { File(it).absoluteFile.normalize().path } == latestPath
    }

    override fun dealOldLog() {
        WarEx.reset()
        PowerLogUtil.resetPendingTagChanges()
        terminalTailFence = false
        currentGamePowerLogTerminalTracker.reset()
        currentGameTerminalEvidencePosition = null
        latestObservedCreateGameTimestamp = null
        currentGameResultHandled = false
        terminalInputFenceSupersededByNewQueue = false
        terminalResultRecoveryAttempted.set(false)
        terminalQueueEvidenceCleared.set(false)

        logFile?.let {
            val unfinishedGameStart = unfinishedGameStartOffset(it.path())
            val replayExistingGame = unfinishedGameStart != null
            log.info {
                "POWER_LOG_ATTACH_PROBE path=${it.path()} " +
                    "replayExistingGame=$replayExistingGame " +
                    "unfinishedGameStart=${unfinishedGameStart ?: "none"}"
            }
            if (replayExistingGame) {
                // A restart or late attach must reconstruct an already active
                // game before consuming new lines; otherwise the phase machine
                // starts at FILL_DECK with no player mapping and the bot can
                // observe the board without reaching the live turn handler.
                // Replay guards make this state-only and prevent historical UI
                // clicks.
                replayingExistingLog = true
                replayingVerifiedCurrentSessionGame = true
                try {
                    log.info {
                        "Power.log恢复：从未结束对局起点回放 " +
                            "offset=${unfinishedGameStart ?: 0} reason=active-game-detected " +
                            "terminalEvidenceSeed=current-session-latest-unfinished-create"
                    }
                    // Power.log is append-only across multiple games. Replaying
                    // from byte zero makes startup latency proportional to the
                    // entire historical log and suppresses live clicks for the
                    // whole replay. Only the newest unfinished CREATE_GAME block
                    // is needed to rebuild the current WAR model.
                    it.seek(unfinishedGameStart ?: 0L)
                    dealNewLog()
                } finally {
                    replayingExistingLog = false
                    replayingVerifiedCurrentSessionGame = false
                    if (war.currentPhase == WarPhaseEnum.REPLACE_CARD) {
                        ReplaceCardPhaseStrategy.resumeAfterExistingLogReplay()
                    } else {
                        ReplaceCardPhaseStrategy.discardAfterExistingLogReplay()
                    }
                    DeckStrategyActuator.resumeAfterExistingLogReplay()
                    log.info {
                        "E2E恢复完成：当前阶段=${war.currentPhase.comment}，当前步骤=${war.currentTurnStep}"
                    }
                }
            } else {
                log.info {
                    "POWER_LOG_REPLAY_SKIPPED path=${it.path()} replayExistingGame=false " +
                        "reason=terminal-or-no-create e2e=${System.getProperty("hs.script.e2e") == "true"}"
                }
                it.seek(it.length())
                currentGameTerminalEvidencePosition = it.getPosition()
            }
        }
    }

    /**
     * Return the byte offset of the newest unfinished game, or null when the
     * log ends after a completed game. The offset lets the live listener skip
     * all completed historical matches while retaining the existing state
     * reconstruction behavior for a game that is already on screen.
     */
    internal fun unfinishedGameStartOffset(path: String): Long? = runCatching {
        RandomAccessFile(File(path), "r").use { file ->
            val fileLength = file.length()
            var scanEnd = fileLength
            var scannedBytes = 0L
            var newestCreateGame: Long? = null
            var newestTerminalPlayState: Long? = null

            // Power.log is append-only and the newest game is always near EOF.
            // Scanning the whole historical file here can hold the listener for
            // tens of seconds, which is long enough to miss the mulligan window.
            // Walk backwards in bounded chunks and stop as soon as the newest
            // CREATE_GAME marker is found.
            while (scanEnd > 0L && scannedBytes < ACTIVE_GAME_SCAN_MAX_B) {
                val chunkStart = (scanEnd - ACTIVE_GAME_SCAN_CHUNK_B).coerceAtLeast(0L)
                file.seek(chunkStart)
                if (chunkStart > 0L) file.readLine() // discard a partial line
                while (file.filePointer < scanEnd) {
                    val lineStart = file.filePointer
                    val line = file.readLine() ?: break
                    if (line.contains("CREATE_GAME")) newestCreateGame = lineStart
                    if (line.contains("tag=PLAYSTATE value=WON") ||
                        line.contains("tag=PLAYSTATE value=LOST")
                    ) {
                        newestTerminalPlayState = lineStart
                    }
                }
                if (newestCreateGame != null && newestTerminalPlayState != null) break
                scannedBytes += scanEnd - chunkStart
                scanEnd = chunkStart
            }

            val gameStart = newestCreateGame ?: return@runCatching null
            // Because both markers were found while walking backwards, each
            // is the newest occurrence in the file. A terminal marker after
            // the newest CREATE_GAME means the latest game is complete; a
            // marker before it belongs to the previous game and the latest
            // game is still active.
            gameStart.takeUnless { start ->
                newestTerminalPlayState?.let { terminal -> terminal > start } == true
            }
        }
    }.getOrElse { error ->
        log.warn(error) { "POWER_LOG_ACTIVE_GAME_OFFSET_FAILED path=$path" }
        null
    }

    internal fun hasUnfinishedGame(lines: Sequence<String>): Boolean {
        var sawCreateGame = false
        var terminal = false
        lines.forEach { line ->
            when {
                line.contains("CREATE_GAME") -> {
                    sawCreateGame = true
                    terminal = false
                }
                sawCreateGame && (
                    line.contains("tag=PLAYSTATE value=WON") ||
                        line.contains("tag=PLAYSTATE value=LOST")
                    ) -> terminal = true
            }
        }
        return sawCreateGame && !terminal
    }

    /**
     * Power.log has one shared cursor and WAR is one shared model. During
     * replay/restart a scheduled callback can overlap with the replay pass;
     * serialize the whole cursor/phase pass so a reset cannot be overwritten
     * by a stale result callback.
     */
    @Synchronized
    override fun dealNewLog() {
        // During an E2E watchdog restart this method is also used to rebuild
        // the in-memory model from the beginning of Power.log.  The normal
        // listener intentionally yields while a phase handler is working, but
        // applying that gate during replay stops at the first historical turn
        // and later replays old GAME_OVER/matchmaking lines as if they were
        // live input.  That creates duplicate queues, false results, and can
        // make the app appear to close or restart by itself.  Replay must read
        // through EOF; the live scheduled listener keeps the normal gate.
        while (!PauseStatus.isPause && WorkTimeListener.working &&
            (replayingExistingLog || !AbstractPhaseStrategy.dealing)
        ) {
            logFile?.let {
                val line = it.readLine()
                if (line == null) {
                    return@dealNewLog
                }
                // Terminal markers are safety evidence, not only model input.
                // Some current-client GameState.DebugPrintPower lines (notably
                // STATE=COMPLETE) are intentionally excluded by isRelevance;
                // observe every raw line before that parser filter so a
                // completed current match can release result cleanup safely.
                observeCurrentGameTerminalEvidenceLine(line)
                if (PowerLogUtil.isRelevance(line)) {
                    try {
                        resolveLog(line)
                        resolveFaultBackoff.onSuccess()
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        log.info { "POWER_LOG_RESOLVE_INTERRUPTED" }
                        return@dealNewLog
                    } catch (fault: Throwable) {
                        val decision = resolveFaultBackoff.onFailure()
                        log.error(fault) {
                            "POWER_LOG_RESOLVE_FAILED " +
                                "failureCount=${decision.failureCount} " +
                                "retryAfterMs=${decision.delayMs} " +
                                "circuitOpened=${decision.circuitOpened} " +
                                "phase=${war.currentPhase.name} " +
                                "step=${war.currentTurnStep?.name ?: "NONE"} " +
                                "line=${line.take(240)}"
                        }
                        if (decision.circuitOpened) {
                            log.warn {
                                "POWER_LOG_RESOLVE_CIRCUIT_OPEN " +
                                    "retryAfterMs=${decision.delayMs} " +
                                    "failureCount=${decision.failureCount} " +
                                    "action=skip-faulty-line-and-yield"
                            }
                        }
                        try {
                            SystemUtil.delay(decision.delayMs.toInt())
                        } catch (backoffInterrupted: InterruptedException) {
                            Thread.currentThread().interrupt()
                            log.info { "POWER_LOG_RESOLVE_BACKOFF_INTERRUPTED" }
                            return@dealNewLog
                        }
                    }
                }
            } ?: return
        }
    }

    @Synchronized
    private fun resolveLog(line: String) {
        val startsNewGame = line.contains("CREATE_GAME")
        if (terminalTailFence && !startsNewGame) {
            if (log.isDebugEnabled()) {
                log.debug { "忽略结算尾部事件，等待CREATE_GAME: $line" }
            }
            return
        }
        if (startsNewGame) {
            if (terminalTailFence) {
                log.info { "检测到新的CREATE_GAME，打开下一局日志输入" }
            }
            // A new CREATE_GAME can arrive while the previous result screen
            // is still the active phase in the parser.  In that case the
            // subsequent BEGIN_MULLIGAN/TURN lines would otherwise continue
            // through GameOverPhaseStrategy and the UI can visibly enter a
            // new game while the script remains in FILL_DECK/inWar=false.
            // Reset the in-memory model at the boundary before dispatching
            // the first line of the next game.  This is intentionally not a
            // statistics reset: WarEx.reset() preserves the completed-game
            // counters while clearing only the current game model.
            if (war.currentPhase == WarPhaseEnum.GAME_OVER) {
                log.info {
                    "CREATE_GAME边界重置：上一局结算已结束，开始接管下一局"
                }
                WarEx.reset(print = false)
                ReplaceCardPhaseStrategy.resetForNewGame()
            }
            terminalTailFence = false
        }

        val phaseBefore = war.currentPhase
        val stepBefore = war.currentTurnStep
        when (war.currentPhase) {
            WarPhaseEnum.FILL_DECK -> {
                WarPhaseEnum.FILL_DECK.phaseStrategy?.deal(line)
            }

            WarPhaseEnum.GAME_OVER -> {
                WarPhaseEnum.GAME_OVER.phaseStrategy?.deal(line)
            }

            else -> war.currentPhase.phaseStrategy?.deal(line)
        }
        // A GAME_OVER handler may have reset the war while consuming this
        // line. Never re-apply the stale FINAL_GAMEOVER value after reset.
        if (war.currentTurnStep == StepEnum.FINAL_GAMEOVER &&
            war.currentPhase != WarPhaseEnum.FILL_DECK
        ) {
            war.currentPhase = WarPhaseEnum.GAME_OVER
        }
        if (phaseBefore == WarPhaseEnum.GAME_OVER &&
            stepBefore == StepEnum.FINAL_GAMEOVER &&
            war.currentPhase == WarPhaseEnum.GAME_OVER
        ) {
            // The result block contains repeated callbacks after the
            // idempotent GAME_OVER handler has already completed.  This is
            // expected tail traffic, not a phase transition failure.
            log.debug {
                "GAME_OVER_TAIL_CALLBACK_IGNORED " +
                    "phase=GAME_OVER " +
                    "step=${war.currentTurnStep} inWar=${WarEx.inWar}"
            }
        }

        // Set the fence only after the GAME_OVER strategy has consumed the
        // terminal block and reset the in-memory war.  FINAL_GAMEOVER is
        // announced before the following Power.log lines that contain the
        // authoritative PLAYSTATE=LOST/WON.  Fencing as soon as that step is
        // observed drops those lines, leaving the app stuck on the result
        // screen with no result handler or continue click.
        if (phaseBefore == WarPhaseEnum.GAME_OVER &&
            war.currentPhase != WarPhaseEnum.GAME_OVER
        ) {
            terminalTailFence = true
            log.info { "GAME_OVER_TAIL_FENCE enabled; awaiting next CREATE_GAME" }
        }
    }

    fun checkPowerLogSize(): Boolean {
        val logFile = logFile
        logFile ?: return false

        if (ScriptStatus.maxLogSizeB > 0 && logFile.length() + RESERVE_SIZE_B >= ScriptStatus.maxLogSizeB) {
            log.info { "${GAME_WAR_LOG_NAME}即将达到" + (ScriptStatus.maxLogSizeKB) + "KB，准备重启游戏" }
            Core.restart()
            return false
        }
        return true
    }

}
