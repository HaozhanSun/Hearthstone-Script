package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.WorkTime
import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.consts.ROOT_PATH
import club.xiaojiawei.hsscript.controller.javafx.MainController
import club.xiaojiawei.hsscript.controller.javafx.StatisticsController
import club.xiaojiawei.hsscript.controller.javafx.TimeSettingsController
import club.xiaojiawei.hsscript.controller.javafx.settings.SettingsController
import club.xiaojiawei.hsscript.service.Service
import club.xiaojiawei.hsscript.statistics.RecordDaoEx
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

/** Channel-scoped (stable/beta/RC) authenticated command bridge; SetDebugRun stays Beta-only. It invokes controller/policy paths, never shell or game input. */
object BetaControlCommandWatcher {
    const val REQUEST_FILE_NAME = "beta-control.request"
    const val RESPONSE_FILE_NAME = "beta-control.response"
    private const val UI_TIMEOUT_MS = 5_000L
    // SetDebugRun arms the external hard-cap watchdog on the FX thread; its
    // READY handshake budget alone is 10s, so the generic 5s UI timeout
    // reported operation-outcome-unknown for successful enables.
    private const val DEBUG_RUN_UI_TIMEOUT_MS = 20_000L
    private val started = AtomicBoolean(false)
    private val mapper = ObjectMapper()
    private val seenRequestIds = object : LinkedHashMap<String, Long>(256, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 256
    }

    fun start() {
        if (!BuildChannel.isBridgeChannel(BuildInfo.RELEASE_CHANNEL) || !started.compareAndSet(false, true)) return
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
        if (request.operation == BetaControlOperation.GET_CONFIG) {
            write(BetaControlResponse(request.requestId, true, "ok", identity, state, payload = state.configSnapshot))
            return
        }
        if (request.operation == BetaControlOperation.TIME_PRESET_LIST) {
            write(BetaControlResponse(request.requestId, true, "ok", identity, state, payload = state.timeSnapshot))
            return
        }
        if (request.operation == BetaControlOperation.TIME_RULE_LIST) {
            write(BetaControlResponse(request.requestId, true, "ok", identity, state, payload = timeRuleListPayload(request)))
            return
        }
        if (request.operation == BetaControlOperation.STATISTICS &&
            request.statsMode in setOf("", "summary")
        ) {
            // Database read stays off the JavaFX thread.
            val payload = runCatching { statisticsSummaryPayload(request) }.getOrNull()
            if (payload == null) {
                write(BetaControlResponse(request.requestId, false, "statistics-query-failed", identity, safeState()))
            } else {
                write(BetaControlResponse(request.requestId, true, "ok", identity, safeState(), payload = payload))
            }
            return
        }
        val result = java.util.concurrent.CompletableFuture<Pair<Boolean, String>>()
        Platform.runLater {
            result.complete(runCatching { apply(request) }.getOrDefault(false to ""))
        }
        val (accepted, payload) = try {
            result.get(
                if (request.operation == BetaControlOperation.SET_DEBUG_RUN) DEBUG_RUN_UI_TIMEOUT_MS else UI_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
        } catch (_: TimeoutException) {
            write(BetaControlResponse(request.requestId, false, "operation-outcome-unknown", identity, safeState()))
            return
        } catch (_: Throwable) {
            false to ""
        }
        val finalPayload = if (accepted && request.operation == BetaControlOperation.STATISTICS &&
            request.statsMode == "both"
        ) {
            runCatching { statisticsSummaryPayload(request) }.getOrDefault(payload)
        } else {
            payload
        }
        val outcome = when {
            !accepted && request.operation == BetaControlOperation.SET_DEBUG_RUN &&
                DebugRunController.hardCapRefusalReason() != null -> "debug-run-hard-cap-refused"
            !accepted -> "controller-action-rejected"
            request.operation == BetaControlOperation.START ||
                request.operation == BetaControlOperation.RESUME -> "queued"
            request.operation == BetaControlOperation.CHECK_UPDATE -> "checking"
            request.operation == BetaControlOperation.DOWNLOAD_UPDATE -> "downloading"
            request.operation == BetaControlOperation.LAUNCH_GAME ||
                request.operation == BetaControlOperation.LAUNCH_PLATFORM ||
                request.operation == BetaControlOperation.INJECT_GAME -> "queued"
            else -> "ok"
        }
        write(
            BetaControlResponse(
                request.requestId, accepted, outcome, identity, safeState(),
                payload = if (accepted) finalPayload else "",
            ),
        )
    }

    private fun apply(request: BetaControlRequest): Pair<Boolean, String> {
        val controller = WindowUtil.getController(WindowEnum.MAIN) as? MainController
        if (request.operation in BetaControlRemainingOps.operations) {
            return BetaControlRemainingOps.apply(request, controller)
        }
        val accepted = when (request.operation) {
            BetaControlOperation.PAUSE -> controller?.requestPauseFromBetaManualTest() == true
            BetaControlOperation.START -> controller?.requestStartFromBetaManualTest() == true
            BetaControlOperation.RESUME -> controller?.betaControlResume() == true
            BetaControlOperation.CHECK_UPDATE -> controller?.betaControlCheckUpdate() == true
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
            BetaControlOperation.OPEN_SETTINGS_TAB ->
                controller?.betaControlOpenSettingsTab(request.settingsTab) == true
            BetaControlOperation.SET_CONFIG -> applySetConfig(request)
            BetaControlOperation.STATISTICS -> applyStatisticsFilter(request, controller)
            BetaControlOperation.TIME_PRESET_CREATE,
            BetaControlOperation.TIME_PRESET_UPDATE,
            BetaControlOperation.TIME_PRESET_DELETE,
            BetaControlOperation.TIME_RULE_CREATE,
            BetaControlOperation.TIME_RULE_UPDATE,
            BetaControlOperation.TIME_RULE_DELETE -> return applyTimeCrud(request)
            BetaControlOperation.GET_STATE -> true
            else -> false
        }
        return accepted to ""
    }

    /** Rules (never operates) for one preset, or every preset if blank. */
    private fun timeRuleListPayload(request: BetaControlRequest): String {
        val rows = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList()
            .filter { request.presetId.isBlank() || it.id == request.presetId }
            .flatMap { set ->
                set.getTimeRules().mapIndexed { index, rule ->
                    linkedMapOf<String, Any?>(
                        "presetId" to set.id,
                        "presetName" to set.getName(),
                        "jitterSeconds" to set.jitterSeconds,
                        "ruleIndex" to index,
                        "runMode" to rule.runMode.name,
                        "strategyId" to rule.strategyId,
                        "startTime" to rule.workTime.startTime.orEmpty(),
                        "endTime" to rule.workTime.endTime.orEmpty(),
                        "enabled" to rule.enable,
                        "deckPos" to rule.deckPos.sorted(),
                        "expectedRuleToken" to scheduleRuleToken(
                            set.id, index, rule.runMode.name, rule.strategyId,
                            rule.workTime.startTime.orEmpty(),
                            rule.workTime.endTime.orEmpty(), rule.enable,
                        ),
                    )
                }
            }
        return Base64.getEncoder().encodeToString(
            mapper.writeValueAsString(rows).toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun statisticsSummaryPayload(request: BetaControlRequest): String {
        val filter = BetaControlCommandPolicy.statisticsFilter(request)
            ?: error("statistics filter unparseable after policy validation")
        val records = RecordDaoEx.queryRecord(filter.startInclusive, filter.endExclusive)
        val summary = BetaControlStatistics.summarize(BetaControlStatistics.filter(records, filter))
        return Base64.getEncoder().encodeToString(
            mapper.writeValueAsString(summary.toMap(filter)).toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun applyStatisticsFilter(
        request: BetaControlRequest,
        controller: MainController?,
    ): Boolean {
        val filter = BetaControlCommandPolicy.statisticsFilter(request) ?: return false
        if (controller?.betaControlOpenStatistics() != true) return false
        val statistics = WindowUtil.getController(WindowEnum.STATISTICS) as? StatisticsController
            ?: return false
        return statistics.betaControlApplyFilter(filter)
    }

    /** Current canonical values for every allowlisted config key. */
    internal fun currentConfigValues(): Map<String, String> =
        BetaControlConfigAllowlist.specs.associate { spec ->
            spec.key to when (spec.type) {
                BetaControlConfigAllowlist.Type.BOOLEAN ->
                    ConfigUtil.getBoolean(spec.config).toString()
                BetaControlConfigAllowlist.Type.INT ->
                    ConfigUtil.getInt(spec.config).toString()
                BetaControlConfigAllowlist.Type.LONG ->
                    ConfigUtil.getLong(spec.config).toString()
                BetaControlConfigAllowlist.Type.DOUBLE ->
                    BetaControlConfigAllowlist.canonical(
                        spec.key,
                        ConfigUtil.getString(spec.config),
                    ) ?: ConfigUtil.getString(spec.config)
                BetaControlConfigAllowlist.Type.ENUM ->
                    ConfigUtil.getString(spec.config).uppercase()
                BetaControlConfigAllowlist.Type.STRING,
                BetaControlConfigAllowlist.Type.PATH ->
                    ConfigUtil.getString(spec.config)
            }
        }

    private fun putConfigValue(spec: BetaControlConfigAllowlist.Spec, canonical: String) {
        when {
            spec.config == ConfigEnum.FILE_LOG_LEVEL ->
                ConfigExUtil.storeFileLogLevel(canonical)
            spec.type == BetaControlConfigAllowlist.Type.BOOLEAN ->
                ConfigUtil.putBoolean(spec.config, canonical.toBooleanStrict())
            spec.type == BetaControlConfigAllowlist.Type.INT ->
                ConfigUtil.putInt(spec.config, canonical.toInt())
            spec.type == BetaControlConfigAllowlist.Type.LONG ->
                ConfigUtil.putLong(spec.config, canonical.toLong())
            else -> ConfigUtil.putString(spec.config, canonical)
        }
    }

    /**
     * Replicates the bound settings component path: persist the new value,
     * intelligentStartStop the bound service (if any), notify valueChanged,
     * and roll value and service back to the old state on failure.
     */
    private fun applySetConfig(request: BetaControlRequest): Boolean {
        val spec = BetaControlConfigAllowlist.byKey[request.configKey] ?: return false
        val canonical = BetaControlConfigAllowlist.canonical(request.configKey, request.configValue)
            ?: return false
        val oldCanonical = currentConfigValues().getValue(spec.key)
        if (oldCanonical == canonical) {
            refreshSettingsUiIfOpen()
            return true
        }
        fun serviceTransition(from: String, to: String): Boolean {
            val service = spec.config.service ?: return true
            return when (spec.type) {
                BetaControlConfigAllowlist.Type.BOOLEAN -> {
                    @Suppress("UNCHECKED_CAST")
                    val bound = service as Service<Boolean>
                    val started = bound.intelligentStartStop(to.toBooleanStrict())
                    bound.valueChanged(from.toBooleanStrict(), to.toBooleanStrict())
                    started
                }
                BetaControlConfigAllowlist.Type.INT -> {
                    @Suppress("UNCHECKED_CAST")
                    val bound = service as Service<Int>
                    val started = bound.intelligentStartStop(to.toInt())
                    bound.valueChanged(from.toInt(), to.toInt())
                    started
                }
                BetaControlConfigAllowlist.Type.DOUBLE -> {
                    @Suppress("UNCHECKED_CAST")
                    val bound = service as Service<Float>
                    val started = bound.intelligentStartStop(to.toFloat())
                    bound.valueChanged(from.toFloat(), to.toFloat())
                    started
                }
                BetaControlConfigAllowlist.Type.ENUM,
                BetaControlConfigAllowlist.Type.LONG,
                BetaControlConfigAllowlist.Type.STRING,
                BetaControlConfigAllowlist.Type.PATH -> true
            }
        }
        val applied = runCatching {
            putConfigValue(spec, canonical)
            serviceTransition(oldCanonical, canonical)
        }.getOrDefault(false)
        if (!applied || currentConfigValues()[spec.key] != canonical) {
            runCatching {
                putConfigValue(spec, oldCanonical)
                serviceTransition(canonical, oldCanonical)
            }
            refreshSettingsUiIfOpen()
            return false
        }
        refreshSettingsUiIfOpen()
        return true
    }

    private fun refreshSettingsUiIfOpen() {
        runCatching {
            val stage = WindowUtil.getStage(WindowEnum.SETTINGS)
            if (stage?.isShowing == true) {
                (WindowUtil.getController(WindowEnum.SETTINGS) as? SettingsController)
                    ?.refreshBoundConfigComponents()
            }
        }
    }

    private fun refreshTimeUiIfOpen() {
        runCatching {
            val stage = WindowUtil.getStage(WindowEnum.TIME_SETTINGS)
            if (stage?.isShowing == true) {
                (WindowUtil.getController(WindowEnum.TIME_SETTINGS) as? TimeSettingsController)
                    ?.reloadData()
            }
        }
    }

    private fun currentRuleToken(presetId: String, ruleIndex: Int?): String? {
        val preset = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList()
            .singleOrNull { it.id == presetId } ?: return null
        val rule = preset.getTimeRules().getOrNull(ruleIndex ?: return null) ?: return null
        return scheduleRuleToken(
            preset.id, ruleIndex, rule.runMode.name, rule.strategyId,
            rule.workTime.startTime.orEmpty(), rule.workTime.endTime.orEmpty(), rule.enable,
        )
    }

    private fun applyTimeCrud(request: BetaControlRequest): Pair<Boolean, String> {
        val presets = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList()
        val weekday = WorkTimeStatus.readOnlyWorkTimeSetting().toList()
        val result = when (request.operation) {
            BetaControlOperation.TIME_PRESET_CREATE -> BetaControlTimeModel.createPreset(
                presets, weekday, request.presetName, request.copyFromPresetId,
                request.jitterSeconds,
            )
            BetaControlOperation.TIME_PRESET_UPDATE ->
                if (request.dayIndex != null) {
                    BetaControlTimeModel.setWeekdayPreset(
                        presets, weekday, request.dayIndex, request.presetId,
                    )
                } else {
                    BetaControlTimeModel.updatePreset(
                        presets, weekday, request.presetId, request.presetName,
                        request.jitterSeconds,
                    )
                }
            BetaControlOperation.TIME_PRESET_DELETE -> BetaControlTimeModel.deletePreset(
                presets, weekday, request.presetId, request.clearWeekdays,
            )
            BetaControlOperation.TIME_RULE_CREATE ->
                if (request.copyFromRuleIndex != null) {
                    if (currentRuleToken(request.presetId, request.copyFromRuleIndex) !=
                        request.expectedRuleToken
                    ) {
                        return false to ""
                    }
                    BetaControlTimeModel.copyRule(
                        presets, weekday, request.presetId, request.copyFromRuleIndex,
                    )
                } else BetaControlTimeModel.createRule(
                presets, weekday, request.presetId, request.startTime, request.endTime,
                RunModeEnum.valueOf(request.runMode), request.strategyId,
                BetaControlTimeModel.parseDeckPos(request.deckPos) ?: return false to "",
                request.enabled ?: return false to "",
            )
            BetaControlOperation.TIME_RULE_UPDATE -> {
                if (currentRuleToken(request.presetId, request.ruleIndex) !=
                    request.expectedRuleToken
                ) {
                    return false to ""
                }
                BetaControlTimeModel.updateRule(
                    presets, weekday, request.presetId, request.ruleIndex ?: return false to "",
                    request.startTime, request.endTime,
                    RunModeEnum.valueOf(request.runMode), request.strategyId,
                    if (request.deckPos.isBlank()) {
                        null
                    } else {
                        BetaControlTimeModel.parseDeckPos(request.deckPos)
                            ?: return false to ""
                    },
                    request.enabled ?: return false to "",
                )
            }
            BetaControlOperation.TIME_RULE_DELETE -> {
                if (currentRuleToken(request.presetId, request.ruleIndex) !=
                    request.expectedRuleToken
                ) {
                    return false to ""
                }
                BetaControlTimeModel.deleteRule(
                    presets, weekday, request.presetId, request.ruleIndex ?: return false to "",
                )
            }
            else -> null
        } ?: return false to ""
        WorkTimeStatus.storeWorkTimeSchedule(result.presets, result.weekdayPresetIds, request.requestId)
        refreshTimeUiIfOpen()
        val payload = Base64.getEncoder().encodeToString(
            mapper.writeValueAsString(
                linkedMapOf<String, Any?>(
                    "presetId" to result.presetId,
                    "ruleIndex" to result.ruleIndex,
                    "weekdayPresetIds" to result.weekdayPresetIds,
                ),
            ).toByteArray(StandardCharsets.UTF_8),
        )
        return true to payload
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
        val weekdayPresetIds = WorkTimeStatus.readOnlyWorkTimeSetting().toList()
        val scheduleDigest = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList().joinToString(";") { set ->
            listOf(set.id, set.getName(), set.jitterSeconds).joinToString(":") + ":" +
                set.getTimeRules().joinToString(",") { rule ->
                    listOf(
                        rule.runMode.name, rule.strategyId, rule.workTime.startTime,
                        rule.workTime.endTime, rule.enable,
                        rule.deckPos.sorted().joinToString("+"),
                        rule.pairedStrategyIds.entries.sortedBy { it.key }
                            .joinToString("+") { "${it.key}=${it.value}" },
                    ).joinToString("~")
                }
        } + "#" + weekdayPresetIds.joinToString(",")
        val scheduleRows = WorkTimeStatus.readOnlyWorkTimeRuleSet().toList().flatMap { set ->
            set.getTimeRules().mapIndexed { index, rule ->
                val token = scheduleRuleToken(set.id, index, rule.runMode.name, rule.strategyId, rule.workTime.startTime.orEmpty(), rule.workTime.endTime.orEmpty(), rule.enable)
                mapOf(
                    "presetId" to set.id,
                    "presetName" to set.getName(),
                    "jitterSeconds" to set.jitterSeconds,
                    "ruleIndex" to index,
                    "runMode" to rule.runMode.name,
                    "strategyId" to rule.strategyId,
                    "startTime" to rule.workTime.startTime.orEmpty(),
                    "endTime" to rule.workTime.endTime.orEmpty(),
                    "enabled" to rule.enable,
                    "deckPos" to rule.deckPos.sorted(),
                    "pairedStrategyIds" to rule.pairedStrategyIds
                        .mapKeys { it.key.toString() },
                    "expectedRuleToken" to token,
                )
            }
        }
        val scheduleSnapshot = Base64.getEncoder().encodeToString(mapper.writeValueAsString(scheduleRows).toByteArray(StandardCharsets.UTF_8))
        val configValues = currentConfigValues()
        val configDigest = BetaControlConfigAllowlist.digest(configValues)
        val configSnapshot = Base64.getEncoder().encodeToString(
            mapper.writeValueAsString(configValues).toByteArray(StandardCharsets.UTF_8),
        )
        val timeSnapshot = Base64.getEncoder().encodeToString(
            mapper.writeValueAsString(
                linkedMapOf<String, Any?>(
                    "presets" to WorkTimeStatus.readOnlyWorkTimeRuleSet().toList().map { set ->
                        linkedMapOf<String, Any?>(
                            "presetId" to set.id,
                            "presetName" to set.getName(),
                            "jitterSeconds" to set.jitterSeconds,
                            "ruleCount" to set.getTimeRules().size,
                        )
                    },
                    "weekdayPresetIds" to weekdayPresetIds,
                ),
            ).toByteArray(StandardCharsets.UTF_8),
        )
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
            debugSnapshot.state.name, debugSnapshot.endEpochMillis, debugRefusalReason, scheduleDigest, configDigest,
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
            configDigest = configDigest,
            configSnapshot = configSnapshot,
            timeSnapshot = timeSnapshot,
        )
    }

    private fun runtimeIdentity(): BetaControlRuntimeIdentity? = runCatching {
        val channel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL)
        require(BuildChannel.isBridgeChannel(channel)) { "channel-not-bridge-eligible" }
        val root = Path.of(ROOT_PATH).toRealPath()
        require(root.fileName.toString() == BuildChannel.runtimeDirectoryName(channel)) { "channel-root-mismatch" }
        val manifest = mapper.readTree(Files.readAllBytes(root.resolve("deployment-manifest.json")))
        require(manifest.path("releaseChannel").asText() == channel) { "channel-manifest-mismatch" }
        require(manifest.path("runtimeDirectoryName").asText() == BuildChannel.runtimeDirectoryName(channel)) { "channel-manifest-root-mismatch" }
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
        require(embedded.getProperty("channel") == channel && embedded.getProperty("version") == BuildInfo.VERSION && embedded.getProperty("artifactId") == BuildInfo.ARTIFACT_ID)
        BetaControlRuntimeIdentity(channel, BuildInfo.VERSION, BuildInfo.BUILD_TIMESTAMP_PACIFIC, BuildInfo.ARTIFACT_ID, manifest.path("deploymentId").asText(), hash)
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
