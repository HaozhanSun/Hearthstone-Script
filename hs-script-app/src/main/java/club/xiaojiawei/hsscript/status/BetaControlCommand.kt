package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum

data class BetaControlRuntimeIdentity(
    val channel: String,
    val version: String,
    val buildTimestampPacific: String,
    val artifactId: String,
    val deploymentId: String,
    val appJarSha256: String,
)

data class BetaControlRequest(
    val requestId: String,
    val identity: BetaControlRuntimeIdentity,
    val processId: Long,
    val expiresAtEpochMs: Long,
    val operation: String,
    val expectedStateToken: String,
    val runMode: String,
    val strategyId: String,
    val deckSlot: Int?,
    val enabled: Boolean?,
    val minutes: Int?,
    val presetId: String,
    val ruleIndex: Int?,
    val startTime: String,
    val endTime: String,
    val expectedRuleToken: String,
)

data class BetaControlSafeState(
    val stateToken: String,
    val paused: Boolean,
    val working: Boolean,
    val gameAlive: Boolean,
    val currentSessionReady: Boolean,
    val inWar: Boolean,
    val activeMatchmaking: Boolean,
    val terminalCleanupPending: Boolean,
    val manualTestStartAvailable: Boolean,
    val runMode: String?,
    val strategyId: String?,
    val strategyName: String?,
    val deckSlot: Int?,
    val autoStart: Boolean,
    val debugRunState: String,
    val schedulePriority: Boolean,
    val scheduleSnapshot: String,
    // deckSlot above is the effective slot for the current strategy;
    // globalDeckSlot is the raw CHOOSE_DECK_POS fallback.
    val globalDeckSlot: Int? = null,
    val effectiveDeckSlot: Int? = deckSlot,
    val deckSlotSource: String = "",
    val debugRunRefusalReason: String = "",
    val debugRunEndEpochMillis: Long = 0L,
    val debugRunRemainingMillis: Long = 0L,
    val updateChecking: Boolean = false,
    val updateCanUpdate: Boolean = false,
    val updateLatestVersion: String = "",
    val updateCheckResult: String = "",
    val updateLastCheckedAtEpochMs: Long = 0L,
)

data class BetaControlResponse(
    val requestId: String,
    val accepted: Boolean,
    val reason: String,
    val identity: BetaControlRuntimeIdentity?,
    val state: BetaControlSafeState?,
    val processId: Long = ProcessHandle.current().pid(),
)

object BetaControlOperation {
    const val GET_STATE = "GET_STATE"
    const val START = "START"
    const val PAUSE = "PAUSE"
    const val SELECT = "SELECT"
    const val SAVE_DEFAULT_DECK = "SAVE_DEFAULT_DECK"
    const val SET_AUTO_START = "SET_AUTO_START"
    const val SET_DEBUG_RUN = "SET_DEBUG_RUN"
    const val SET_SCHEDULE_RULE = "SET_SCHEDULE_RULE"
    const val SET_SCHEDULE_PRIORITY = "SET_SCHEDULE_PRIORITY"
    const val SHOW_LOG = "SHOW_LOG"
    const val HIDE_LOG = "HIDE_LOG"
    const val OPEN_SETTINGS = "OPEN_SETTINGS"
    const val OPEN_STATISTICS = "OPEN_STATISTICS"
    const val OPEN_TIME_SETTINGS = "OPEN_TIME_SETTINGS"
    const val RESUME = "RESUME"
    const val CHECK_UPDATE = "CHECK_UPDATE"
    const val RESET_STATS = "RESET_STATS"
    const val OPEN_VERSION = "OPEN_VERSION"
    const val CLEAR_LOG = "CLEAR_LOG"

    val values = setOf(
        GET_STATE, START, PAUSE, SELECT, SAVE_DEFAULT_DECK, SET_AUTO_START,
        SET_DEBUG_RUN, SET_SCHEDULE_RULE, SET_SCHEDULE_PRIORITY, SHOW_LOG,
        HIDE_LOG, OPEN_SETTINGS, OPEN_STATISTICS, OPEN_TIME_SETTINGS,
        RESUME, CHECK_UPDATE, RESET_STATS, OPEN_VERSION, CLEAR_LOG,
    )
}

object BetaControlCommandCodec {
    const val SCHEMA = "1"
    private const val MAX_BYTES = 24 * 1024
    private val KEY = Regex("[A-Za-z][A-Za-z0-9]*")
    private val ID = Regex("[A-Za-z0-9-]{1,96}")

    fun parseRequest(content: String): BetaControlRequest {
        require(content.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "request-too-large" }
        val fields = linkedMapOf<String, String>()
        content.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val split = line.indexOf('=')
            require(split > 0) { "malformed-request-line" }
            val key = line.substring(0, split)
            val value = line.substring(split + 1)
            require(KEY.matches(key)) { "malformed-request-key" }
            require(value.length <= 1024 && !value.contains('\r') && !value.contains('\n')) { "malformed-request-value" }
            require(fields.put(key, value) == null) { "duplicate-request-field" }
        }
        val required = setOf(
            "schema", "requestId", "channel", "version", "buildTimestampPacific", "artifactId",
            "deploymentId", "appJarSha256", "processId", "expiresAtEpochMs", "operation",
            "expectedStateToken", "runMode", "strategyId", "deckSlot", "enabled", "minutes",
            "presetId", "ruleIndex", "startTime", "endTime", "expectedRuleToken",
        )
        require(fields.keys == required) { "unexpected-request-fields" }
        require(fields.getValue("schema") == SCHEMA) { "unsupported-schema" }
        require(ID.matches(fields.getValue("requestId"))) { "invalid-request-id" }
        val operation = fields.getValue("operation")
        require(operation in BetaControlOperation.values) { "operation-not-allowlisted" }
        val processId = fields.getValue("processId").toLongOrNull()
        require(processId != null && processId > 0) { "invalid-process-id" }
        val expiry = fields.getValue("expiresAtEpochMs").toLongOrNull()
        require(expiry != null && expiry > 0) { "invalid-request-expiry" }
        val deckSlot = fields.getValue("deckSlot").takeIf(String::isNotBlank)?.toIntOrNull()
        require(fields.getValue("deckSlot").isBlank() || deckSlot != null) { "invalid-deck-slot" }
        val enabled = fields.getValue("enabled").takeIf(String::isNotBlank)?.toBooleanStrictOrNull()
        require(fields.getValue("enabled").isBlank() || enabled != null) { "invalid-enabled" }
        val minutes = fields.getValue("minutes").takeIf(String::isNotBlank)?.toIntOrNull()
        require(fields.getValue("minutes").isBlank() || minutes != null) { "invalid-minutes" }
        val ruleIndex = fields.getValue("ruleIndex").takeIf(String::isNotBlank)?.toIntOrNull()
        require(fields.getValue("ruleIndex").isBlank() || ruleIndex != null) { "invalid-rule-index" }
        return BetaControlRequest(
            requestId = fields.getValue("requestId"),
            identity = BetaControlRuntimeIdentity(
                fields.getValue("channel"), fields.getValue("version"), fields.getValue("buildTimestampPacific"),
                fields.getValue("artifactId"), fields.getValue("deploymentId"), fields.getValue("appJarSha256"),
            ),
            processId = processId,
            expiresAtEpochMs = expiry,
            operation = operation,
            expectedStateToken = fields.getValue("expectedStateToken"),
            runMode = fields.getValue("runMode"),
            strategyId = fields.getValue("strategyId"),
            deckSlot = deckSlot,
            enabled = enabled,
            minutes = minutes,
            presetId = fields.getValue("presetId"),
            ruleIndex = ruleIndex,
            startTime = fields.getValue("startTime"),
            endTime = fields.getValue("endTime"),
            expectedRuleToken = fields.getValue("expectedRuleToken"),
        )
    }

    fun encodeRequest(request: BetaControlRequest): String = buildString {
        appendLine("schema=$SCHEMA")
        appendLine("requestId=${request.requestId}")
        appendLine("channel=${request.identity.channel}")
        appendLine("version=${request.identity.version}")
        appendLine("buildTimestampPacific=${request.identity.buildTimestampPacific}")
        appendLine("artifactId=${request.identity.artifactId}")
        appendLine("deploymentId=${request.identity.deploymentId}")
        appendLine("appJarSha256=${request.identity.appJarSha256}")
        appendLine("processId=${request.processId}")
        appendLine("expiresAtEpochMs=${request.expiresAtEpochMs}")
        appendLine("operation=${request.operation}")
        appendLine("expectedStateToken=${request.expectedStateToken}")
        appendLine("runMode=${request.runMode}")
        appendLine("strategyId=${request.strategyId}")
        appendLine("deckSlot=${request.deckSlot ?: ""}")
        appendLine("enabled=${request.enabled ?: ""}")
        appendLine("minutes=${request.minutes ?: ""}")
        appendLine("presetId=${request.presetId}")
        appendLine("ruleIndex=${request.ruleIndex ?: ""}")
        appendLine("startTime=${request.startTime}")
        appendLine("endTime=${request.endTime}")
        appendLine("expectedRuleToken=${request.expectedRuleToken}")
    }

    fun encodeResponse(response: BetaControlResponse): String = buildString {
        appendLine("schema=$SCHEMA")
        appendLine("requestId=${response.requestId}")
        appendLine("accepted=${response.accepted}")
        appendLine("reason=${response.reason}")
        appendLine("processId=${response.processId}")
        appendLine("channel=${response.identity?.channel.orEmpty()}")
        appendLine("version=${response.identity?.version.orEmpty()}")
        appendLine("deploymentId=${response.identity?.deploymentId.orEmpty()}")
        appendLine("appJarSha256=${response.identity?.appJarSha256.orEmpty()}")
        appendLine("stateToken=${response.state?.stateToken.orEmpty()}")
        appendLine("paused=${response.state?.paused ?: ""}")
        appendLine("working=${response.state?.working ?: ""}")
        appendLine("gameAlive=${response.state?.gameAlive ?: ""}")
        appendLine("currentSessionReady=${response.state?.currentSessionReady ?: ""}")
        appendLine("inWar=${response.state?.inWar ?: ""}")
        appendLine("activeMatchmaking=${response.state?.activeMatchmaking ?: ""}")
        appendLine("terminalCleanupPending=${response.state?.terminalCleanupPending ?: ""}")
        appendLine("manualTestStartAvailable=${response.state?.manualTestStartAvailable ?: ""}")
        appendLine("runMode=${response.state?.runMode.orEmpty()}")
        appendLine("strategyId=${response.state?.strategyId.orEmpty()}")
        appendLine("strategyName=${response.state?.strategyName.orEmpty()}")
        appendLine("deckSlot=${response.state?.deckSlot ?: ""}")
        appendLine("autoStart=${response.state?.autoStart ?: ""}")
        appendLine("debugRunState=${response.state?.debugRunState.orEmpty()}")
        appendLine("schedulePriority=${response.state?.schedulePriority ?: ""}")
        appendLine("scheduleSnapshot=${response.state?.scheduleSnapshot.orEmpty()}")
        appendLine("globalDeckSlot=${response.state?.globalDeckSlot ?: ""}")
        appendLine("effectiveDeckSlot=${response.state?.effectiveDeckSlot ?: ""}")
        appendLine("deckSlotSource=${response.state?.deckSlotSource.orEmpty()}")
        appendLine("debugRunRefusalReason=${response.state?.debugRunRefusalReason.orEmpty()}")
        appendLine("debugRunEndEpochMillis=${response.state?.debugRunEndEpochMillis ?: ""}")
        appendLine("debugRunRemainingMillis=${response.state?.debugRunRemainingMillis ?: ""}")
        appendLine("updateChecking=${response.state?.updateChecking ?: ""}")
        appendLine("updateCanUpdate=${response.state?.updateCanUpdate ?: ""}")
        appendLine("updateLatestVersion=${response.state?.updateLatestVersion.orEmpty()}")
        appendLine("updateCheckResult=${response.state?.updateCheckResult.orEmpty()}")
        appendLine("updateLastCheckedAtEpochMs=${response.state?.updateLastCheckedAtEpochMs ?: ""}")
    }
}

object BetaControlCommandPolicy {
    private val time = Regex("(?:[01]\\d|2[0-3]):[0-5]\\d")
    private val safeUiOperations = setOf(
        BetaControlOperation.GET_STATE, BetaControlOperation.PAUSE,
        BetaControlOperation.SHOW_LOG, BetaControlOperation.HIDE_LOG,
        BetaControlOperation.OPEN_SETTINGS, BetaControlOperation.OPEN_STATISTICS,
        BetaControlOperation.OPEN_TIME_SETTINGS, BetaControlOperation.OPEN_VERSION,
        BetaControlOperation.CLEAR_LOG,
    )

    fun validateIdentity(
        request: BetaControlRequest,
        expected: BetaControlRuntimeIdentity,
        currentPid: Long,
        nowEpochMs: Long,
    ): String? = when {
        request.identity != expected || expected.channel != "beta" -> "runtime-identity-mismatch"
        request.processId != currentPid -> "process-id-mismatch"
        request.expiresAtEpochMs <= nowEpochMs -> "request-expired"
        request.expiresAtEpochMs - nowEpochMs > 30_000L -> "request-expiry-too-long"
        else -> null
    }

    fun evaluate(
        request: BetaControlRequest,
        state: BetaControlSafeState,
        loadedStrategyIds: Set<String>,
        strategyModes: Map<String, Set<RunModeEnum>>,
    ): String? {
        if (request.operation !in BetaControlOperation.values) return "operation-not-allowlisted"
        if (request.operation !in safeUiOperations && request.expectedStateToken != state.stateToken) return "state-token-mismatch"
        if (request.operation in safeUiOperations) return null
        // RESUME mirrors the UI Start toggle for an already-live game, so it
        // requires the paused state (state-token guarded above) but must not
        // inherit START's idle fence. CHECK_UPDATE only dispatches an async
        // version check, so it is token-guarded without the idle fence.
        // Every other mutation keeps the full idle fence, START included.
        when (request.operation) {
            BetaControlOperation.PAUSE, BetaControlOperation.CHECK_UPDATE -> Unit
            BetaControlOperation.RESUME -> if (!state.paused) return "paused-required"
            else -> {
                if (!state.paused) return "paused-required"
                if (state.working) return "working"
                if (state.gameAlive) return "game-alive"
                if (state.currentSessionReady) return "current-game-session"
                if (state.inWar) return "active-game"
                if (state.activeMatchmaking) return "active-matchmaking"
                if (state.terminalCleanupPending) return "terminal-cleanup-pending"
            }
        }
        when (request.operation) {
            BetaControlOperation.START, BetaControlOperation.RESUME,
            BetaControlOperation.CHECK_UPDATE -> Unit
            BetaControlOperation.RESET_STATS ->
                if (request.enabled != true) return "reset-stats-confirm-required"
            BetaControlOperation.SELECT -> {
                if (request.runMode !in BetaSelectorAllowlist.runModes) return "run-mode-not-allowlisted"
                if (request.strategyId !in BetaSelectorAllowlist.strategyIds || request.strategyId !in loadedStrategyIds) return "strategy-not-allowlisted"
                if (RunModeEnum.valueOf(request.runMode) !in strategyModes[request.strategyId].orEmpty()) return "strategy-mode-mismatch"
                if (request.deckSlot != null && request.deckSlot !in 1..9) return "deck-slot-out-of-range"
            }
            BetaControlOperation.SAVE_DEFAULT_DECK -> {
                if (request.strategyId !in loadedStrategyIds || request.deckSlot !in 1..9) return "deck-binding-invalid"
            }
            BetaControlOperation.SET_AUTO_START, BetaControlOperation.SET_SCHEDULE_PRIORITY ->
                if (request.enabled == null) return "enabled-required"
            BetaControlOperation.SET_DEBUG_RUN -> {
                if (request.enabled == null) return "enabled-required"
                if (request.enabled && request.minutes !in 1..30) return "debug-run-duration-required-or-out-of-range"
                if (!request.enabled && request.minutes != null) return "debug-run-disable-duration-forbidden"
            }
            BetaControlOperation.SET_SCHEDULE_RULE -> {
                if (request.presetId.isBlank() || request.ruleIndex !in 0..31 || request.expectedRuleToken.isBlank()) return "schedule-cas-required"
                if (!time.matches(request.startTime) || !time.matches(request.endTime)) return "schedule-time-invalid"
                if (request.runMode !in BetaSelectorAllowlist.runModes || request.strategyId !in loadedStrategyIds ||
                    RunModeEnum.valueOf(request.runMode) !in strategyModes[request.strategyId].orEmpty()) return "schedule-selection-invalid"
                if (request.enabled == null) return "enabled-required"
            }
            else -> Unit
        }
        return null
    }
}
