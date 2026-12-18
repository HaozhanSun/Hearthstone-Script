package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.consts.ROOT_PATH
import club.xiaojiawei.hsscript.controller.javafx.MainController
import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.enums.WindowEnum
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.utils.ConfigUtil
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.utils.WindowUtil
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
import com.fasterxml.jackson.databind.ObjectMapper
import javafx.application.Platform
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object BetaSelectorCommandWatcher {
    const val REQUEST_FILE_NAME = "beta-selector.request"
    const val RESPONSE_FILE_NAME = "beta-selector.response"
    private const val UI_TIMEOUT_MS = 5_000L

    private val started = AtomicBoolean(false)
    private var executor: ScheduledExecutorService? = null
    private val expiryRestoreCoordinator = BetaSelectorManualTestLeaseExpiryCoordinator { action ->
        Platform.runLater(action)
    }

    fun start() {
        if (!BuildChannel.isBridgeChannel(BuildInfo.RELEASE_CHANNEL)) return
        if (!started.compareAndSet(false, true)) return
        executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "Beta Selector Command Watcher").apply { isDaemon = true }
        }.also { service ->
            service.scheduleWithFixedDelay(::poll, 250, 250, TimeUnit.MILLISECONDS)
        }
        log.info { "BETA_SELECTOR_WATCHER_STARTED path=${requestPath()}" }
    }

    internal fun requestPath(rootPath: String = ROOT_PATH): Path = Path.of(rootPath, REQUEST_FILE_NAME)
    internal fun responsePath(rootPath: String = ROOT_PATH): Path = Path.of(rootPath, RESPONSE_FILE_NAME)

    private fun poll() {
        if (DeckStrategyManager.betaManualTestSelectionActive()) {
            val currentState = safeState()
            val safeToRestore = currentState.paused &&
                !currentState.working &&
                !currentState.gameAlive &&
                !currentState.currentSessionReady &&
                !currentState.inWar &&
                !currentState.activeMatchmaking
            if (safeToRestore &&
                DeckStrategyManager.betaManualTestSelectionExpiryDue(System.currentTimeMillis())
            ) {
                expiryRestoreCoordinator.post {
                    val finalState = safeState()
                    DeckStrategyManager.expireBetaManualTestSelectionIfDue(
                        nowEpochMs = System.currentTimeMillis(),
                        safeToRestore = finalState.paused &&
                            !finalState.working &&
                            !finalState.gameAlive &&
                            !finalState.currentSessionReady &&
                            !finalState.inWar &&
                            !finalState.activeMatchmaking,
                    )
                }
            }
        }
        val requestPath = requestPath()
        if (!Files.isRegularFile(requestPath)) return
        val content = try {
            Files.readString(requestPath, StandardCharsets.UTF_8).also { Files.deleteIfExists(requestPath) }
        } catch (error: Throwable) {
            log.warn(error) { "BETA_SELECTOR_COMMAND_READ_FAILED path=$requestPath" }
            return
        }
        val request = try {
            BetaSelectorCommandCodec.parseRequest(content)
        } catch (error: Throwable) {
            val requestId = "invalid-${System.currentTimeMillis()}"
            writeResponse(BetaSelectorResponse(
                requestId,
                false,
                error.message ?: "malformed-request",
                readback(),
            ))
            return
        }

        val lease = BetaSelectorCommandLease()
        val result = CompletableFuture<BetaSelectorResponse>()
        try {
            Platform.runLater {
                if (!lease.claim()) return@runLater
                val response = service().handle(request) { lease.beginCommit() }
                lease.complete()
                result.complete(response)
            }
            val response = result.get(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            writeResponse(response)
        } catch (error: Throwable) {
            if (lease.cancel()) {
                writeResponse(BetaSelectorResponse(
                    request.requestId,
                    false,
                    "ui-apply-timeout",
                    readback(),
                ))
            } else {
                // COMMITTING is an atomic boundary: do not publish a
                // definitive timeout while the mutation/readback is in flight.
                runCatching { result.get(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                    .onSuccess(::writeResponse)
            }
            log.warn(error) { "BETA_SELECTOR_COMMAND_FAILED requestId=${request.requestId}" }
        }
    }

    private fun service(): BetaSelectorCommandService = BetaSelectorCommandService(
        expectedIdentity = ::identity,
        safeState = ::safeState,
        strategies = {
            DeckStrategyManager.deckStrategies.map { strategy ->
                BetaSelectorStrategyDescriptor(strategy.id(), strategy.name(), strategy.runModes.toSet())
            }
        },
        beginManualTestLease = { request ->
            val expiresAt = request.manualTestLeaseExpiresAtEpochMs
                ?: error("manual-test-lease-expiry-required")
            if (!DeckStrategyManager.beginBetaManualTestSelection(
                    request.requestId, expiresAt, request.strategyId, RunModeEnum.valueOf(request.runMode),
                )) {
                error("manual-test-lease-active-or-strategy-not-loaded")
            }
        },
        cancelManualTestLease = {
            DeckStrategyManager.cancelBetaManualTestSelection()
        },
        resumeManualTest = { request ->
            val controller = WindowUtil.getController(WindowEnum.MAIN) as? MainController
                ?: error("main-controller-unavailable")
            if (!DeckStrategyManager.reserveBetaManualTestStart(request.runMode, request.strategyId)) {
                error("manual-test-start-reservation-failed")
            }
            if (!controller.requestStartFromBetaManualTest()) {
                DeckStrategyManager.releaseReservedBetaManualTestStart()
                error("manual-test-start-request-rejected")
            }
        },
        pauseManualTest = {
            val controller = WindowUtil.getController(WindowEnum.MAIN) as? MainController
                ?: error("main-controller-unavailable")
            if (!controller.requestPauseFromBetaManualTest()) {
                error("manual-test-pause-request-rejected")
            }
        },
        updateScheduleRuleMode = { request ->
            require(WorkTimeListener.isCurrentScheduledRule(request.schedulePresetId, request.scheduleRuleIndex)) {
                "schedule-rule-not-currently-active"
            }
            val currentRuleSets = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList()
            val activePresetId = WorkTimeStatus.nowWorkTimeRuleSet()?.id
            val update = BetaScheduleRuleModeUpdate.apply(currentRuleSets, activePresetId, request)
            WorkTimeStatus.storeWorkTimeRuleSet(update.ruleSets, changeId = request.requestId)
            val persistedPreset = WorkTimeStatus.readOnlyWorkTimeRuleSet()
                .toList()
                .singleOrNull { it.id == request.schedulePresetId }
                ?: error("schedule-preset-readback-missing")
            val persistedRule = persistedPreset.getTimeRules().getOrNull(request.scheduleRuleIndex)
                ?: error("schedule-rule-readback-missing")
            BetaSelectorScheduleRuleReadback(
                presetId = persistedPreset.id,
                ruleIndex = request.scheduleRuleIndex,
                runMode = persistedRule.runMode.name,
                startTime = persistedRule.workTime.startTime.orEmpty(),
                endTime = persistedRule.workTime.endTime.orEmpty(),
                strategyId = persistedRule.strategyId,
            )
        },
        applySelection = { mode, descriptor ->
            val strategy = DeckStrategyManager.deckStrategies.firstOrNull { it.id() == descriptor.id }
                ?: error("strategy-not-loaded")
            val previousMode = DeckStrategyManager.currentRunModeProperty.get()
            val previousStrategy = DeckStrategyManager.currentDeckStrategyProperty.get()
            val previousModeConfig = ConfigUtil.getString(ConfigEnum.DEFAULT_RUN_MODE)
            val previousRunModes = strategy.runModes.copyOf()
            try {
                BetaSelectorRuntimeSelectionApplyPolicy.prioritizeMode(strategy.runModes, mode)
                DeckStrategyManager.currentRunMode = mode
                DeckStrategyManager.currentDeckStrategy = strategy
                ConfigUtil.putString(ConfigEnum.DEFAULT_RUN_MODE, mode.name, true)
                DeckStrategyManager.refreshRuntimeSelectionSnapshot("beta-selector-command")
            } catch (error: Throwable) {
                previousRunModes.copyInto(strategy.runModes)
                runCatching { DeckStrategyManager.currentDeckStrategy = previousStrategy }
                runCatching { DeckStrategyManager.currentRunMode = previousMode }
                runCatching { ConfigUtil.putString(ConfigEnum.DEFAULT_RUN_MODE, previousModeConfig, true) }
                throw error
            }
        },
        readback = ::readback,
    )

    private fun identity(): BetaSelectorRuntimeIdentity {
        val channel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL)
        val deploymentId = runCatching {
            val root = Path.of(ROOT_PATH).toRealPath()
            require(root.fileName.toString() == BuildChannel.runtimeDirectoryName(channel)) { "channel-root-mismatch" }
            val manifest = ObjectMapper().readTree(root.resolve("deployment-manifest.json").toFile())
            require(manifest.path("releaseChannel").asText() == channel) { "channel-manifest-mismatch" }
            require(manifest.path("runtimeDirectoryName").asText() == BuildChannel.runtimeDirectoryName(channel)) { "channel-manifest-root-mismatch" }
            manifest.path("deploymentId").asText("")
        }.getOrDefault("")
        return BetaSelectorRuntimeIdentity(
            channel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL),
            version = BuildInfo.VERSION,
            buildTimestampPacific = BuildInfo.BUILD_TIMESTAMP_PACIFIC,
            artifactId = BuildInfo.ARTIFACT_ID,
            deploymentId = deploymentId,
        )
    }

    private fun safeState(): BetaSelectorSafeState {
        val snapshot = DeckStrategyManager.currentRuntimeSelectionSnapshot()
        val manualLease = DeckStrategyManager.betaManualTestSelectionReadback()
        val manualLeaseActive = DeckStrategyManager.betaManualTestSelectionActive()
        return BetaSelectorSafeState(
            paused = PauseStatus.isPause,
            working = WorkTimeListener.working,
            gameAlive = runCatching { GameUtil.isAliveOfGame() }.getOrDefault(true),
            currentSessionReady = runCatching { ScreenStateRecovery.isCurrentGameSessionReadyForStart() }
                .getOrDefault(true),
            inWar = WarEx.inWar,
            activeMatchmaking = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
                LifecycleTrace.hasRecentMatchmakingInputIntent(),
            scheduleOverrideActive = snapshot.fromSchedule,
            terminalCleanupPending = runCatching {
                GameUtil.isTerminalGameState() || MandatoryRankSurrenderGuard.isPending() ||
                    MandatoryRankSurrenderGuard.isTerminalCleanupPending()
            }.getOrDefault(true),
            manualTestLeaseActive = manualLeaseActive,
            manualTestLeaseExpiresAtEpochMs = manualLease.second,
            manualTestLeaseRunMode = DeckStrategyManager.betaManualTestSelectionRunMode().takeIf { manualLeaseActive },
            manualTestLeaseStrategyId = snapshot.strategyId.takeIf { manualLeaseActive },
            manualTestStartAvailable = DeckStrategyManager.betaManualTestSelectionStartAvailable(),
        )
    }

    private fun readback(): BetaSelectorReadback {
        val identity = identity()
        val snapshot = DeckStrategyManager.currentRuntimeSelectionSnapshot()
        val manualLease = DeckStrategyManager.betaManualTestSelectionReadback()
        return BetaSelectorReadback(
            identity = identity,
            runMode = snapshot.runMode?.name,
            strategyId = snapshot.strategyId,
            strategyName = snapshot.strategyName,
            state = snapshot.state.name,
            manualTestLeaseState = manualLease.first,
            manualTestLeaseExpiresAtEpochMs = manualLease.second,
            paused = PauseStatus.isPause,
        )
    }

    private fun writeResponse(response: BetaSelectorResponse) {
        val path = responsePath()
        val temporary = path.resolveSibling(".${path.fileName}.${response.requestId}.tmp")
        try {
            Files.writeString(temporary, BetaSelectorCommandCodec.encodeResponse(response), StandardCharsets.UTF_8)
            Files.move(
                temporary,
                path,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (error: Throwable) {
            Files.deleteIfExists(temporary)
            log.warn(error) { "BETA_SELECTOR_RESPONSE_WRITE_FAILED path=$path" }
        }
    }
}

internal class BetaSelectorManualTestLeaseExpiryCoordinator(
    private val dispatchOnFx: (() -> Unit) -> Unit,
) {
    private val posted = AtomicBoolean(false)

    fun post(action: () -> Unit): Boolean {
        if (!posted.compareAndSet(false, true)) return false
        return try {
            dispatchOnFx {
                try {
                    action()
                } finally {
                    posted.set(false)
                }
            }
            true
        } catch (error: Throwable) {
            posted.set(false)
            throw error
        }
    }
}
