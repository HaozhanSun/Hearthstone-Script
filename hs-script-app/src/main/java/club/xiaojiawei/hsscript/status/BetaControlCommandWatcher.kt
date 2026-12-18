package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.WorkTime
import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.consts.ROOT_PATH
import club.xiaojiawei.hsscript.controller.javafx.MainController
import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.enums.WindowEnum
import club.xiaojiawei.hsscript.listener.VersionListener
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
import club.xiaojiawei.hsscript.utils.ConfigExUtil
import club.xiaojiawei.hsscript.utils.ConfigUtil
import club.xiaojiawei.hsscript.utils.ConfigUtil.getBoolean
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.utils.WindowUtil
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import javafx.application.Platform
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/** Beta-only authenticated command bridge. It invokes controller/policy paths, never shell or game input. */
object BetaControlCommandWatcher {
    const val REQUEST_FILE_NAME = "beta-control.request"
    const val RESPONSE_FILE_NAME = "beta-control.response"
    private const val UI_TIMEOUT_MS = 5_000L
    private val started = AtomicBoolean(false)
    private val mapper = ObjectMapper()
    private val seenRequestIds = object : LinkedHashMap<String, Long>(256, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 256
    }

    fun start() {
        if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) != "beta" || !started.compareAndSet(false, true)) return
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "Beta Control Command Watcher").apply { isDaemon = true }
        }.scheduleWithFixedDelay(::poll, 250, 250, TimeUnit.MILLISECONDS)
        log.info { "BETA_CONTROL_COMMAND_WATCHER_STARTED path=${requestPath()}" }
    }

    internal fun requestPath(root: String = ROOT_PATH): Path = Path.of(root, REQUEST_FILE_NAME)
    internal fun responsePath(root: String = ROOT_PATH): Path = Path.of(root, RESPONSE_FILE_NAME)

    private fun poll() {
        val path = requestPath()
        if (!Files.isRegularFile(path)) return
        val content = runCatching { Files.readString(path, StandardCharsets.UTF_8).also { Files.deleteIfExists(path) } }
            .getOrElse { log.warn(it) { "BETA_CONTROL_COMMAND_READ_FAILED" }; return }
        val request = runCatching { BetaControlCommandCodec.parseRequest(content) }.getOrElse {
            write(BetaControlResponse("invalid", false, it.message ?: "malformed-request", null, null)); return
        }
        val identity = runtimeIdentity()
        if (identity == null) {
            write(BetaControlResponse(request.requestId, false, "runtime-identity-unavailable", null, null))
            return
        }
        val identityReason = BetaControlCommandPolicy.validateIdentity(
            request, identity, ProcessHandle.current().pid(), System.currentTimeMillis(),
        )
        if (identityReason != null) { write(BetaControlResponse(request.requestId, false, identityReason, identity, null)); return }
        synchronized(seenRequestIds) {
            if (seenRequestIds.containsKey(request.requestId)) {
                write(BetaControlResponse(request.requestId, false, "request-replayed", identity, safeState())); return
            }
            seenRequestIds[request.requestId] = System.currentTimeMillis()
        }
        val state = safeState()
        val reason = BetaControlCommandPolicy.evaluate(
            request, state, DeckStrategyManager.deckStrategies.map { it.id() }.toSet(),
            DeckStrategyManager.deckStrategies.associate { it.id() to it.runModes.toSet() },
        )
        if (reason != null) { write(BetaControlResponse(request.requestId, false, reason, identity, state)); return }
        if (request.operation == BetaControlOperation.GET_STATE) { write(BetaControlResponse(request.requestId, true, "ok", identity, state)); return }
        val result = java.util.concurrent.CompletableFuture<Boolean>()
        Platform.runLater {
            result.complete(runCatching { apply(request) }.getOrDefault(false))
        }
        val accepted = try {
            result.get(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            write(BetaControlResponse(request.requestId, false, "operation-outcome-unknown", identity, safeState()))
            return
        } catch (_: Throwable) {
            false
        }
        val outcome = when {
            !accepted && request.operation == BetaControlOperation.SET_DEBUG_RUN &&
                DebugRunController.hardCapRefusalReason() != null -> "debug-run-hard-cap-refused"
            !accepted -> "controller-action-rejected"
            request.operation == BetaControlOperation.START ||
                request.operation == BetaControlOperation.RESUME -> "queued"
            request.operation == BetaControlOperation.CHECK_UPDATE -> "checking"
            else -> "ok"
        }
        write(BetaControlResponse(request.requestId, accepted, outcome, identity, safeState()))
    }

    private fun apply(request: BetaControlRequest): Boolean {
        val controller = WindowUtil.getController(WindowEnum.MAIN) as? MainController
        return when (request.operation) {
            BetaControlOperation.PAUSE -> controller?.requestPauseFromBetaManualTest() == true
            BetaControlOperation.START -> controller?.requestStartFromBetaManualTest() == true
            BetaControlOperation.RESUME -> controller?.betaControlResume() == true
            BetaControlOperation.CHECK_UPDATE -> controller?.betaControlCheckUpdate() == true
            BetaControlOperation.RESET_STATS -> controller?.betaControlResetStatistics() == true
            BetaControlOperation.OPEN_VERSION -> controller?.betaControlOpenVersion() == true
            BetaControlOperation.CLEAR_LOG -> controller?.betaControlClearLog() == true
            BetaControlOperation.SELECT -> controller?.betaControlSelect(
                RunModeEnum.valueOf(request.runMode), request.strategyId, request.deckSlot,
            ) == true &&
                safeState().runMode == request.runMode && safeState().strategyId == request.strategyId &&
                (request.deckSlot == null ||
                    (safeState().effectiveDeckSlot == request.deckSlot &&
                        StrategyDefaultDeckSlotBindings.deckSlotForStrategy(request.strategyId) == request.deckSlot))
            BetaControlOperation.SAVE_DEFAULT_DECK -> controller?.betaControlSaveDefaultDeck(request.strategyId, request.deckSlot!!) == true &&
                StrategyDefaultDeckSlotBindings.deckSlotForStrategy(request.strategyId) == request.deckSlot &&
                (safeState().strategyId != request.strategyId || safeState().effectiveDeckSlot == request.deckSlot)
            BetaControlOperation.SET_AUTO_START -> controller?.betaControlSetAutoStart(request.enabled!!) == true &&
                ConfigUtil.getBoolean(ConfigEnum.START_ON_OPEN) == request.enabled
            BetaControlOperation.SET_DEBUG_RUN -> controller?.betaControlSetDebugRun(request.enabled!!, request.minutes) == true &&
                (!request.enabled || DebugRunController.snapshot().state == DebugRunLease.State.ACTIVE)
            BetaControlOperation.SET_SCHEDULE_PRIORITY -> controller?.betaControlSetSchedulePriority(request.enabled!!) == true &&
                ConfigUtil.getBoolean(ConfigEnum.WORK_TIME_RULE_HIGH_PRIORITY) == request.enabled
            BetaControlOperation.SET_SCHEDULE_RULE -> applyScheduleRule(request) && verifyScheduleRule(request)
            BetaControlOperation.SHOW_LOG -> controller?.betaControlShowLog() == true
            BetaControlOperation.HIDE_LOG -> controller?.betaControlHideLog() == true
            BetaControlOperation.OPEN_SETTINGS -> controller?.betaControlOpenSettings() == true
            BetaControlOperation.OPEN_STATISTICS -> controller?.betaControlOpenStatistics() == true
            BetaControlOperation.OPEN_TIME_SETTINGS -> controller?.betaControlOpenTimeSettings() == true
            BetaControlOperation.GET_STATE -> true
            else -> false
        }
    }

    private fun applyScheduleRule(request: BetaControlRequest): Boolean {
        val preset = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList().singleOrNull { it.id == request.presetId } ?: return false
        val rule = preset.getTimeRules().getOrNull(request.ruleIndex ?: return false) ?: return false
        val token = scheduleRuleToken(preset.id, request.ruleIndex, rule.runMode.name, rule.strategyId, rule.workTime.startTime.orEmpty(), rule.workTime.endTime.orEmpty(), rule.enable)
        if (token != request.expectedRuleToken) return false
        val rules = preset.getTimeRules().map { it.clone() }.toMutableList()
        val replacement = rules[request.ruleIndex]
        replacement.runMode = RunModeEnum.valueOf(request.runMode)
        replacement.strategyId = request.strategyId
        replacement.workTime = WorkTime(request.startTime, request.endTime)
        replacement.enable = request.enabled!!
        val sets = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList().map { set ->
            if (set.id == preset.id) set.clone().also { it.setTimeRules(rules) } else set.clone()
        }
        WorkTimeStatus.storeWorkTimeRuleSet(sets, request.requestId)
        return true
    }

    private fun verifyScheduleRule(request: BetaControlRequest): Boolean {
        val preset = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList().singleOrNull { it.id == request.presetId } ?: return false
        val rule = preset.getTimeRules().getOrNull(request.ruleIndex ?: return false) ?: return false
        return rule.runMode.name == request.runMode && rule.strategyId == request.strategyId &&
            rule.workTime.startTime == request.startTime && rule.workTime.endTime == request.endTime &&
            rule.enable == request.enabled
    }

    internal fun scheduleRuleToken(presetId: String, index: Int, mode: String, strategyId: String, start: String, end: String, enabled: Boolean): String =
        listOf(presetId, index, mode, strategyId, start, end, enabled).joinToString("|")

    private fun safeState(): BetaControlSafeState {
        val snapshot = DeckStrategyManager.currentRuntimeSelectionSnapshot()
        val gameAlive = runCatching { GameUtil.isAliveOfGame() }.getOrDefault(true)
        val session = runCatching { club.xiaojiawei.hsscript.status.ScreenStateRecovery.isCurrentGameSessionReadyForStart() }.getOrDefault(true)
        val activeMatchmaking = LifecycleTrace.hasRecentActiveMatchmakingScreen() || LifecycleTrace.hasRecentMatchmakingInputIntent()
        val terminal = runCatching {
            GameUtil.isTerminalGameState() || MandatoryRankSurrenderGuard.isPending() || MandatoryRankSurrenderGuard.isTerminalCleanupPending()
        }.getOrDefault(true)
        val scheduleDigest = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList().joinToString(";") { set ->
            set.id + ":" + set.getTimeRules().joinToString(",") { rule ->
                listOf(rule.runMode.name, rule.strategyId, rule.workTime.startTime, rule.workTime.endTime, rule.enable).joinToString("~")
            }
        }
        val scheduleRows = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList().flatMap { set ->
            set.getTimeRules().mapIndexed { index, rule ->
                val token = scheduleRuleToken(set.id, index, rule.runMode.name, rule.strategyId, rule.workTime.startTime.orEmpty(), rule.workTime.endTime.orEmpty(), rule.enable)
                mapOf(
                    "presetId" to set.id,
                    "ruleIndex" to index,
                    "runMode" to rule.runMode.name,
                    "strategyId" to rule.strategyId,
                    "startTime" to rule.workTime.startTime.orEmpty(),
                    "endTime" to rule.workTime.endTime.orEmpty(),
                    "enabled" to rule.enable,
                    "expectedRuleToken" to token,
                )
            }
        }
        val scheduleSnapshot = Base64.getEncoder().encodeToString(mapper.writeValueAsString(scheduleRows).toByteArray(StandardCharsets.UTF_8))
        val globalDeckSlots = ConfigExUtil.getChooseDeckPos()
        val globalDeckSlot = globalDeckSlots.firstOrNull()
        val deckChoice = StrategyDefaultDeckSlotBindings.chooseDeckSlots(
            rule = null, strategyId = snapshot.strategyId, globalDeckSlots = globalDeckSlots,
        )
        val scheduleDeckSlot = snapshot.deckSlot?.takeIf { snapshot.fromSchedule }
        val effectiveDeckSlot = scheduleDeckSlot ?: deckChoice.deckSlots.firstOrNull()
        val deckSlotSource = if (scheduleDeckSlot != null) "schedule" else deckChoice.assignmentReason
        val debugSnapshot = DebugRunController.snapshot()
        val debugRefusalReason = DebugRunController.hardCapRefusalReason().orEmpty()
        val schedulePriority = ConfigUtil.getBoolean(ConfigEnum.WORK_TIME_RULE_HIGH_PRIORITY)
        val canonical = listOf(
            PauseStatus.isPause, WorkTimeListener.working, gameAlive, session, WarEx.inWar,
            activeMatchmaking, terminal, snapshot.runMode?.name, snapshot.strategyId,
            effectiveDeckSlot, globalDeckSlot,
            ConfigUtil.getBoolean(ConfigEnum.START_ON_OPEN), schedulePriority,
            debugSnapshot.state.name, debugSnapshot.endEpochMillis, debugRefusalReason, scheduleDigest,
        ).joinToString("|")
        val token = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).joinToString("") { "%02x".format(it) }
        return BetaControlSafeState(
            stateToken = token,
            paused = PauseStatus.isPause,
            working = WorkTimeListener.working,
            gameAlive = gameAlive,
            currentSessionReady = session,
            inWar = WarEx.inWar,
            activeMatchmaking = activeMatchmaking,
            terminalCleanupPending = terminal,
            manualTestStartAvailable = DeckStrategyManager.betaManualTestSelectionStartAvailable(),
            runMode = snapshot.runMode?.name,
            strategyId = snapshot.strategyId,
            strategyName = snapshot.strategyName,
            deckSlot = effectiveDeckSlot,
            autoStart = ConfigUtil.getBoolean(ConfigEnum.START_ON_OPEN),
            debugRunState = debugSnapshot.state.name,
            schedulePriority = schedulePriority,
            scheduleSnapshot = scheduleSnapshot,
            globalDeckSlot = globalDeckSlot,
            effectiveDeckSlot = effectiveDeckSlot,
            deckSlotSource = deckSlotSource,
            debugRunRefusalReason = debugRefusalReason,
            debugRunEndEpochMillis = debugSnapshot.endEpochMillis,
            debugRunRemainingMillis = debugSnapshot.remainingMillis,
            updateChecking = VersionListener.checking,
            updateCanUpdate = VersionListener.canUpdate,
            updateLatestVersion = VersionListener.latestRelease?.tagName
                ?.replace(Regex("[^A-Za-z0-9._-]"), "_").orEmpty(),
            updateCheckResult = VersionListener.lastCheckResult,
            updateLastCheckedAtEpochMs = VersionListener.lastCheckedAtEpochMs,
        )
    }

    private fun runtimeIdentity(): BetaControlRuntimeIdentity? = runCatching {
        require(BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta")
        val root = Path.of(ROOT_PATH).toRealPath()
        val manifest = mapper.readTree(Files.readAllBytes(root.resolve("deployment-manifest.json")))
        require(manifest.path("releaseChannel").asText() == "beta")
        require(manifest.path("buildTimestampPacific").asText() == BuildInfo.BUILD_TIMESTAMP_PACIFIC)
        val jar = root.resolve(manifest.path("appJar").asText()).toRealPath()
        val loaded = Path.of(BetaControlCommandWatcher::class.java.protectionDomain.codeSource.location.toURI()).toRealPath()
        require(jar == loaded) { "loaded-app-artifact-mismatch" }
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(jar).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        require(hash.equals(manifest.path("appJarSha256").asText(), true)) { "manifest-app-hash-mismatch" }
        val embedded = Properties().also { p -> ZipFile(jar.toFile()).use { z -> z.getInputStream(requireNotNull(z.getEntry("build.info"))).use(p::load) } }
        require(embedded.getProperty("channel") == "beta" && embedded.getProperty("version") == BuildInfo.VERSION && embedded.getProperty("artifactId") == BuildInfo.ARTIFACT_ID)
        BetaControlRuntimeIdentity("beta", BuildInfo.VERSION, BuildInfo.BUILD_TIMESTAMP_PACIFIC, BuildInfo.ARTIFACT_ID, manifest.path("deploymentId").asText(), hash)
    }.getOrElse { log.warn(it) { "BETA_CONTROL_IDENTITY_REJECTED" }; null }

    private fun write(response: BetaControlResponse) {
        val path = responsePath()
        val temp = path.resolveSibling(".${path.fileName}.${response.requestId}.tmp")
        runCatching {
            Files.writeString(temp, BetaControlCommandCodec.encodeResponse(response), StandardCharsets.UTF_8)
            Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }.onFailure { Files.deleteIfExists(temp); log.warn(it) { "BETA_CONTROL_RESPONSE_WRITE_FAILED" } }
    }
}
