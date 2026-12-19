package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.Base64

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
    // Schema 2 (group B) fields. Defaults keep older call sites compiling;
    // the wire codec always carries every field explicitly.
    val settingsTab: String = "",
    val configKey: String = "",
    val configValue: String = "",
    val presetName: String = "",
    val copyFromPresetId: String = "",
    val jitterSeconds: Int? = null,
    val deckPos: String = "",
    val dayIndex: Int? = null,
    val statsStart: String = "",
    val statsEnd: String = "",
    val statsStrategyId: String = "",
    val statsRunMode: String = "",
    val statsNonSurrenderOnly: Boolean? = null,
    val statsKnownSurrenderOnly: Boolean? = null,
    val statsExcludePractice: Boolean? = null,
    val statsResult: String = "",
    /** Statistics mode: "", "summary", "filter" or "both". */
    val statsMode: String = "",
    /** TimeRuleCreate: copy this rule index instead of creating fresh. */
    val copyFromRuleIndex: Int? = null,
    /** TimePresetDelete: clear weekday mappings in the same clone. */
    val clearWeekdays: Boolean = false,
    // CLI-remaining fields (generic params): destructive / launch /
    // download / card-group / plugin operations.
    /** Explicit confirm flag for destructive or fenced operations. */
    val confirm: Boolean = false,
    val groupName: String = "",
    val newGroupName: String = "",
    /** Raw JSON array of card entries for card-group create/update/import. */
    val cardsJson: String = "",
    val overwrite: Boolean = false,
    val pluginId: String = "",
    val controlIndex: Int? = null,
    /** Plugin control invoke value; null toggles. */
    val controlValue: Boolean? = null,
    /** Base64 JSON stats backup for RestoreStats. */
    val backupJsonB64: String = "",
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
    /** Digest of the tier-1 config values; also folded into [stateToken]. */
    val configDigest: String = "",
    /** Base64 JSON object of tier-1 config key to canonical value. */
    val configSnapshot: String = "",
    /** Base64 JSON object: presets (id/name/jitter/rule count) + weekday ids. */
    val timeSnapshot: String = "",
)

data class BetaControlResponse(
    val requestId: String,
    val accepted: Boolean,
    val reason: String,
    val identity: BetaControlRuntimeIdentity?,
    val state: BetaControlSafeState?,
    val processId: Long = ProcessHandle.current().pid(),
    /** Base64 JSON operation payload (statistics summary, created ids). */
    val payload: String = "",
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
    // Schema 2 (group B), group C generic-op contract: PascalCase client
    // names OpenSettingsTab/GetConfig/SetConfig/Statistics/TimePreset*/
    // TimeRule* with arguments in the paramsJsonB64 field.
    const val OPEN_SETTINGS_TAB = "OPEN_SETTINGS_TAB"
    const val GET_CONFIG = "GET_CONFIG"
    const val SET_CONFIG = "SET_CONFIG"
    const val STATISTICS = "STATISTICS"
    const val TIME_PRESET_LIST = "TIME_PRESET_LIST"
    const val TIME_PRESET_CREATE = "TIME_PRESET_CREATE"
    const val TIME_PRESET_UPDATE = "TIME_PRESET_UPDATE"
    const val TIME_PRESET_DELETE = "TIME_PRESET_DELETE"
    const val TIME_RULE_LIST = "TIME_RULE_LIST"
    const val TIME_RULE_CREATE = "TIME_RULE_CREATE"
    const val TIME_RULE_UPDATE = "TIME_RULE_UPDATE"
    const val TIME_RULE_DELETE = "TIME_RULE_DELETE"
    // CLI-remaining: stats backup/restore, update download fence, launch
    // buttons, card-group CRUD/import/export, plugin controls.
    const val STATS_SNAPSHOT = "STATS_SNAPSHOT"
    const val RESTORE_STATS = "RESTORE_STATS"
    const val UPDATE_STATUS = "UPDATE_STATUS"
    const val DOWNLOAD_UPDATE = "DOWNLOAD_UPDATE"
    const val LAUNCH_GAME = "LAUNCH_GAME"
    const val LAUNCH_PLATFORM = "LAUNCH_PLATFORM"
    const val INJECT_GAME = "INJECT_GAME"
    const val INJECT_STATUS = "INJECT_STATUS"
    const val CARD_GROUP_LIST = "CARD_GROUP_LIST"
    const val CARD_GROUP_GET = "CARD_GROUP_GET"
    const val CARD_GROUP_CREATE = "CARD_GROUP_CREATE"
    const val CARD_GROUP_UPDATE = "CARD_GROUP_UPDATE"
    const val CARD_GROUP_DELETE = "CARD_GROUP_DELETE"
    const val CARD_GROUP_COPY = "CARD_GROUP_COPY"
    const val CARD_GROUP_IMPORT = "CARD_GROUP_IMPORT"
    const val CARD_GROUP_EXPORT = "CARD_GROUP_EXPORT"
    const val PLUGIN_LIST = "PLUGIN_LIST"
    const val PLUGIN_SET_ENABLED = "PLUGIN_SET_ENABLED"
    const val PLUGIN_CONTROL_LIST = "PLUGIN_CONTROL_LIST"
    const val PLUGIN_CONTROL_INVOKE = "PLUGIN_CONTROL_INVOKE"

    val genericValues = setOf(
        OPEN_SETTINGS_TAB, GET_CONFIG, SET_CONFIG, STATISTICS,
        TIME_PRESET_LIST, TIME_PRESET_CREATE, TIME_PRESET_UPDATE,
        TIME_PRESET_DELETE, TIME_RULE_LIST, TIME_RULE_CREATE,
        TIME_RULE_UPDATE, TIME_RULE_DELETE,
        RESUME, CHECK_UPDATE, RESET_STATS, OPEN_VERSION, CLEAR_LOG,
        STATS_SNAPSHOT, RESTORE_STATS, UPDATE_STATUS, DOWNLOAD_UPDATE,
        LAUNCH_GAME, LAUNCH_PLATFORM, INJECT_GAME, INJECT_STATUS,
        CARD_GROUP_LIST, CARD_GROUP_GET, CARD_GROUP_CREATE,
        CARD_GROUP_UPDATE, CARD_GROUP_DELETE, CARD_GROUP_COPY,
        CARD_GROUP_IMPORT, CARD_GROUP_EXPORT,
        PLUGIN_LIST, PLUGIN_SET_ENABLED, PLUGIN_CONTROL_LIST,
        PLUGIN_CONTROL_INVOKE,
    )

    val values = setOf(
        GET_STATE, START, PAUSE, SELECT, SAVE_DEFAULT_DECK, SET_AUTO_START,
        SET_DEBUG_RUN, SET_SCHEDULE_RULE, SET_SCHEDULE_PRIORITY, SHOW_LOG,
        HIDE_LOG, OPEN_SETTINGS, OPEN_STATISTICS, OPEN_TIME_SETTINGS,
        RESUME, CHECK_UPDATE, RESET_STATS, OPEN_VERSION, CLEAR_LOG,
        OPEN_SETTINGS_TAB, GET_CONFIG, SET_CONFIG, STATISTICS,
        TIME_PRESET_LIST, TIME_PRESET_CREATE, TIME_PRESET_UPDATE,
        TIME_PRESET_DELETE, TIME_RULE_LIST, TIME_RULE_CREATE,
        TIME_RULE_UPDATE, TIME_RULE_DELETE,
        STATS_SNAPSHOT, RESTORE_STATS, UPDATE_STATUS, DOWNLOAD_UPDATE,
        LAUNCH_GAME, LAUNCH_PLATFORM, INJECT_GAME, INJECT_STATUS,
        CARD_GROUP_LIST, CARD_GROUP_GET, CARD_GROUP_CREATE,
        CARD_GROUP_UPDATE, CARD_GROUP_DELETE, CARD_GROUP_COPY,
        CARD_GROUP_IMPORT, CARD_GROUP_EXPORT,
        PLUGIN_LIST, PLUGIN_SET_ENABLED, PLUGIN_CONTROL_LIST,
        PLUGIN_CONTROL_INVOKE,
    )

    /** Settings tabs the bridge may open, by WindowEnum name. */
    val settingsTabs = setOf(
        "INIT_SETTINGS", "ADVANCED_SETTINGS", "PLUGIN_SETTINGS",
        "STRATEGY_SETTINGS", "CARD_GROUP_SETTINGS", "DEVELOPER_SETTINGS",
        "ABOUT",
    )
}

object BetaControlCommandCodec {
    const val SCHEMA = "2"
    private const val MAX_BYTES = 128 * 1024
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
            require(value.length <= (if (key == "paramsJsonB64") 98304 else 1024) && !value.contains('\r') && !value.contains('\n')) { "malformed-request-value" }
            require(fields.put(key, value) == null) { "duplicate-request-field" }
        }
        val required = setOf(
            "schema", "requestId", "channel", "version", "buildTimestampPacific", "artifactId",
            "deploymentId", "appJarSha256", "processId", "expiresAtEpochMs", "operation",
            "expectedStateToken", "runMode", "strategyId", "deckSlot", "enabled", "minutes",
            "presetId", "ruleIndex", "startTime", "endTime", "expectedRuleToken",
        )
        // Generic (group B/C) operations carry arguments in paramsJsonB64;
        // it is the only optional field and no other field may appear.
        require(fields.keys == required || fields.keys == required + "paramsJsonB64") {
            "unexpected-request-fields"
        }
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
        val base = BetaControlRequest(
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
        val paramsB64 = fields["paramsJsonB64"].orEmpty()
        if (paramsB64.isEmpty()) return base
        require(operation in BetaControlOperation.genericValues) { "params-not-allowed" }
        return applyParams(base, paramsB64)
    }

    private val mapper = ObjectMapper()

    private val paramKeys = setOf(
        "tab", "settingsTab", "key", "configKey", "value", "configValue",
        "name", "presetName", "preset", "presetId", "id", "copyFromPresetId",
        "copyFrom", "jitterSeconds", "jitter", "ruleIndex", "copyFromRuleIndex",
        "expectedRuleToken", "startTime", "endTime", "start", "end",
        "runMode", "strategyId", "enabled", "deckPos", "dayIndex", "weekday",
        "clearWeekdays", "mode", "applyFilter", "statsStart", "statsEnd",
        "statsStrategyId", "statsRunMode", "nonSurrenderOnly",
        "statsNonSurrenderOnly", "knownSurrenderOnly",
        "statsKnownSurrenderOnly", "excludePractice", "statsExcludePractice",
        "result", "statsResult",
        "confirm", "groupName", "newGroupName", "cards", "overwrite",
        "pluginId", "controlIndex", "controlValue", "backupJsonB64",
    )

    private fun JsonNode?.textOrNull(): String? = when {
        this == null || isNull -> null
        isTextual -> asText()
        isBoolean || isNumber -> asText()
        else -> throw IllegalArgumentException("invalid-params-value")
    }

    private fun JsonNode?.boolOrNull(): Boolean? = when {
        this == null || isNull -> null
        isBoolean -> asBoolean()
        isTextual -> asText().toBooleanStrictOrNull()
            ?: throw IllegalArgumentException("invalid-params-value")
        else -> throw IllegalArgumentException("invalid-params-value")
    }

    private fun JsonNode?.intOrNull(): Int? = when {
        this == null || isNull -> null
        isIntegralNumber -> asInt()
        isTextual -> asText().toIntOrNull()
            ?: throw IllegalArgumentException("invalid-params-value")
        else -> throw IllegalArgumentException("invalid-params-value")
    }

    /** Decode paramsJsonB64 (group C contract) into typed request fields. */
    private fun applyParams(base: BetaControlRequest, paramsB64: String): BetaControlRequest {
        val json = runCatching {
            String(Base64.getDecoder().decode(paramsB64), Charsets.UTF_8)
        }.getOrElse { throw IllegalArgumentException("invalid-paramsJsonB64") }
        require(json.toByteArray(Charsets.UTF_8).size <= 65536) { "params-too-large" }
        val root = runCatching { mapper.readTree(json) }
            .getOrElse { throw IllegalArgumentException("invalid-params-json") }
        require(root.isObject) { "invalid-params-json" }
        val keys = root.fieldNames().asSequence().toSet()
        require(keys.all { it in paramKeys }) { "unknown-params-key" }
        fun node(vararg names: String): JsonNode? =
            names.firstNotNullOfOrNull { name -> root.get(name)?.takeUnless { it.isNull } }
        fun text(vararg names: String): String? = node(*names).textOrNull()
        val deckPosNode = node("deckPos")
        val deckPos = when {
            deckPosNode == null -> base.deckPos
            deckPosNode.isArray -> deckPosNode.joinToString(",") {
                it.intOrNull()?.toString()
                    ?: throw IllegalArgumentException("invalid-params-value")
            }
            else -> deckPosNode.textOrNull().orEmpty()
        }
        val isStatistics = base.operation == BetaControlOperation.STATISTICS
        val tabRaw = text("tab", "settingsTab").orEmpty()
        val tab = when (tabRaw.uppercase().replace('-', '_')) {
            "", "INIT", "INIT_SETTINGS" -> if (tabRaw.isEmpty()) "" else "INIT_SETTINGS"
            "ADVANCED", "ADVANCED_SETTINGS" -> "ADVANCED_SETTINGS"
            "PLUGIN", "PLUGIN_SETTINGS" -> "PLUGIN_SETTINGS"
            "STRATEGY", "STRATEGY_SETTINGS" -> "STRATEGY_SETTINGS"
            "CARD_GROUP", "CARD_GROUP_SETTINGS" -> "CARD_GROUP_SETTINGS"
            "DEVELOPER", "DEVELOPER_SETTINGS" -> "DEVELOPER_SETTINGS"
            "ABOUT" -> "ABOUT"
            else -> tabRaw.uppercase()
        }
        val modeRaw = text("mode").orEmpty().lowercase()
        val applyFilter = node("applyFilter").boolOrNull()
        return base.copy(
            runMode = text("runMode") ?: base.runMode,
            strategyId = text("strategyId") ?: base.strategyId,
            enabled = node("enabled").boolOrNull() ?: base.enabled,
            presetId = text("presetId", "preset", "id") ?: base.presetId,
            ruleIndex = node("ruleIndex").intOrNull() ?: base.ruleIndex,
            startTime = if (isStatistics) base.startTime
                else text("startTime", "start") ?: base.startTime,
            endTime = if (isStatistics) base.endTime
                else text("endTime", "end") ?: base.endTime,
            expectedRuleToken = text("expectedRuleToken") ?: base.expectedRuleToken,
            settingsTab = tab,
            configKey = text("configKey", "key").orEmpty().uppercase(),
            configValue = text("configValue", "value").orEmpty(),
            presetName = text("presetName", "name").orEmpty(),
            copyFromPresetId = text("copyFromPresetId", "copyFrom").orEmpty(),
            jitterSeconds = node("jitterSeconds", "jitter").intOrNull(),
            deckPos = deckPos,
            dayIndex = node("dayIndex", "weekday").intOrNull(),
            statsStart = text("statsStart", "start").orEmpty(),
            statsEnd = text("statsEnd", "end").orEmpty(),
            statsStrategyId = text("statsStrategyId")
                ?: if (isStatistics) text("strategyId").orEmpty() else "",
            statsRunMode = text("statsRunMode")
                ?: if (isStatistics) text("runMode").orEmpty() else "",
            statsNonSurrenderOnly = node("statsNonSurrenderOnly", "nonSurrenderOnly").boolOrNull(),
            statsKnownSurrenderOnly = node("statsKnownSurrenderOnly", "knownSurrenderOnly").boolOrNull(),
            statsExcludePractice = node("statsExcludePractice", "excludePractice").boolOrNull(),
            statsResult = text("statsResult", "result").orEmpty(),
            statsMode = when {
                modeRaw.isNotEmpty() -> modeRaw
                applyFilter == true -> "filter"
                else -> ""
            },
            copyFromRuleIndex = node("copyFromRuleIndex").intOrNull(),
            clearWeekdays = node("clearWeekdays").boolOrNull() ?: false,
            confirm = node("confirm").boolOrNull() ?: false,
            groupName = text("groupName").orEmpty(),
            newGroupName = text("newGroupName").orEmpty(),
            cardsJson = node("cards")?.let { cardsNode ->
                require(cardsNode.isArray) { "invalid-params-value" }
                mapper.writeValueAsString(cardsNode)
            }.orEmpty(),
            overwrite = node("overwrite").boolOrNull() ?: false,
            pluginId = text("pluginId").orEmpty(),
            controlIndex = node("controlIndex").intOrNull(),
            controlValue = node("controlValue").boolOrNull(),
            backupJsonB64 = text("backupJsonB64").orEmpty(),
        )
    }

    /** Encode typed generic-op fields back into paramsJsonB64. */
    private fun paramsJsonB64(request: BetaControlRequest): String {
        if (request.operation !in BetaControlOperation.genericValues) return ""
        val params = linkedMapOf<String, Any?>()
        fun put(key: String, value: Any?) {
            if (value != null && value != "") params[key] = value
        }
        put("tab", request.settingsTab)
        put("key", request.configKey)
        put("value", request.configValue)
        put("name", request.presetName)
        put("presetId", request.presetId)
        put("copyFromPresetId", request.copyFromPresetId)
        put("jitterSeconds", request.jitterSeconds)
        put("ruleIndex", request.ruleIndex)
        put("copyFromRuleIndex", request.copyFromRuleIndex)
        put("expectedRuleToken", request.expectedRuleToken)
        put("startTime", request.startTime)
        put("endTime", request.endTime)
        put("runMode", request.runMode)
        put("strategyId", request.strategyId)
        put("enabled", request.enabled)
        put("deckPos", request.deckPos)
        put("dayIndex", request.dayIndex)
        if (request.clearWeekdays) params["clearWeekdays"] = true
        put("mode", request.statsMode)
        put("statsStart", request.statsStart)
        put("statsEnd", request.statsEnd)
        put("statsStrategyId", request.statsStrategyId)
        put("statsRunMode", request.statsRunMode)
        put("nonSurrenderOnly", request.statsNonSurrenderOnly)
        put("knownSurrenderOnly", request.statsKnownSurrenderOnly)
        put("excludePractice", request.statsExcludePractice)
        put("result", request.statsResult)
        if (request.confirm) params["confirm"] = true
        put("groupName", request.groupName)
        put("newGroupName", request.newGroupName)
        if (request.cardsJson.isNotEmpty()) {
            params["cards"] = mapper.readTree(request.cardsJson)
        }
        if (request.overwrite) params["overwrite"] = true
        put("pluginId", request.pluginId)
        put("controlIndex", request.controlIndex)
        put("controlValue", request.controlValue)
        put("backupJsonB64", request.backupJsonB64)
        val json = mapper.writeValueAsString(params)
        return Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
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
        appendLine("paramsJsonB64=${paramsJsonB64(request)}")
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
        appendLine("configDigest=${response.state?.configDigest.orEmpty()}")
        appendLine("configSnapshot=${response.state?.configSnapshot.orEmpty()}")
        appendLine("timeSnapshot=${response.state?.timeSnapshot.orEmpty()}")
        appendLine("payload=${response.payload}")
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
        BetaControlOperation.OPEN_SETTINGS_TAB, BetaControlOperation.GET_CONFIG,
        BetaControlOperation.STATISTICS,
        BetaControlOperation.TIME_PRESET_LIST, BetaControlOperation.TIME_RULE_LIST,
        BetaControlOperation.STATS_SNAPSHOT, BetaControlOperation.UPDATE_STATUS,
        BetaControlOperation.INJECT_STATUS, BetaControlOperation.CARD_GROUP_LIST,
        BetaControlOperation.CARD_GROUP_GET, BetaControlOperation.CARD_GROUP_EXPORT,
        BetaControlOperation.PLUGIN_LIST, BetaControlOperation.PLUGIN_CONTROL_LIST,
    )

    fun validateIdentity(
        request: BetaControlRequest,
        expected: BetaControlRuntimeIdentity,
        currentPid: Long,
        nowEpochMs: Long,
    ): String? = when {
        expected.channel !in setOf("stable", "beta", "release-candidate") ||
            request.identity != expected -> "runtime-identity-mismatch"
        request.operation == BetaControlOperation.SET_DEBUG_RUN &&
            expected.channel != "beta" -> "debug-run-beta-only"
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
        if (request.operation in safeUiOperations) return validateSafeOperation(request)
        // RESUME mirrors the UI Start toggle for an already-live game: paused-only,
        // no idle fence. CHECK_UPDATE/PAUSE: token-guarded, no fence. Every other
        // mutation (START, SET_CONFIG, TIME_* CRUD, ...) keeps the full idle fence.
        when (request.operation) {
            BetaControlOperation.PAUSE, BetaControlOperation.CHECK_UPDATE -> Unit
            // Launch/inject mirror the developer-settings buttons: paused
            // and not working, but the game/platform may already be alive
            // (the UI launch path is platform + game + inject).
            BetaControlOperation.LAUNCH_GAME, BetaControlOperation.LAUNCH_PLATFORM,
            BetaControlOperation.INJECT_GAME -> {
                if (!state.paused) return "paused-required"
                if (state.working) return "working"
                if (state.inWar) return "active-game"
                if (state.activeMatchmaking) return "active-matchmaking"
                if (state.terminalCleanupPending) return "terminal-cleanup-pending"
            }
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
                if (request.enabled != true && !request.confirm) {
                    return "reset-stats-confirm-required"
                }
            BetaControlOperation.RESTORE_STATS -> {
                if (!request.confirm) return "restore-stats-confirm-required"
                if (request.backupJsonB64.isBlank()) return "stats-backup-required"
            }
            BetaControlOperation.DOWNLOAD_UPDATE ->
                // Check-only by default: downloading a release always
                // needs the explicit confirm flag, and never executes it.
                if (!request.confirm) return "download-update-confirm-required"
            BetaControlOperation.LAUNCH_GAME, BetaControlOperation.LAUNCH_PLATFORM,
            BetaControlOperation.INJECT_GAME ->
                if (!request.confirm) return "launch-confirm-required"
            BetaControlOperation.CARD_GROUP_CREATE, BetaControlOperation.CARD_GROUP_IMPORT -> {
                if (!BetaControlCardGroups.validGroupName(request.groupName)) {
                    return "card-group-name-invalid"
                }
                if (request.operation == BetaControlOperation.CARD_GROUP_IMPORT &&
                    !request.confirm
                ) {
                    return "card-group-import-confirm-required"
                }
            }
            BetaControlOperation.CARD_GROUP_UPDATE -> {
                if (!request.confirm) return "card-group-update-confirm-required"
                if (!BetaControlCardGroups.validGroupName(request.groupName)) {
                    return "card-group-name-invalid"
                }
                if (request.newGroupName.isNotEmpty() &&
                    !BetaControlCardGroups.validGroupName(request.newGroupName)
                ) {
                    return "card-group-name-invalid"
                }
            }
            BetaControlOperation.CARD_GROUP_DELETE -> {
                if (!request.confirm) return "card-group-delete-confirm-required"
                if (!BetaControlCardGroups.validGroupName(request.groupName)) {
                    return "card-group-name-invalid"
                }
            }
            BetaControlOperation.CARD_GROUP_COPY -> {
                if (!BetaControlCardGroups.validGroupName(request.groupName) ||
                    !BetaControlCardGroups.validGroupName(request.newGroupName)
                ) {
                    return "card-group-name-invalid"
                }
            }
            BetaControlOperation.PLUGIN_SET_ENABLED -> {
                if (!request.confirm) return "plugin-set-enabled-confirm-required"
                if (request.pluginId.isBlank() || request.enabled == null) {
                    return "plugin-id-and-enabled-required"
                }
            }
            BetaControlOperation.PLUGIN_CONTROL_INVOKE -> {
                if (!request.confirm) return "plugin-control-confirm-required"
                if (request.pluginId.isBlank() ||
                    request.controlIndex == null ||
                    request.controlIndex !in 0 until BetaControlPluginControls.MAX_CONTROLS
                ) {
                    return "plugin-control-invalid"
                }
            }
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
            BetaControlOperation.SET_CONFIG -> {
                BetaControlConfigAllowlist.validate(request.configKey, request.configValue)
                    ?.let { return it }
                val spec = BetaControlConfigAllowlist.byKey[request.configKey]
                if (spec?.confirmRequired == true && !request.confirm) {
                    return "config-confirm-required"
                }
            }
            BetaControlOperation.TIME_PRESET_CREATE -> {
                if (!BetaControlTimeModel.validPresetName(request.presetName)) return "preset-name-invalid"
                if (request.jitterSeconds != null &&
                    request.jitterSeconds !in 0..BetaControlTimeModel.MAX_JITTER_SECONDS
                ) return "jitter-out-of-range"
            }
            BetaControlOperation.TIME_PRESET_UPDATE -> {
                // With dayIndex this assigns/clears a weekday preset
                // (blank presetId clears); otherwise rename/jitter.
                if (request.dayIndex != null) {
                    if (request.dayIndex !in 0 until BetaControlTimeModel.WEEKDAY_COUNT) {
                        return "day-index-out-of-range"
                    }
                } else {
                    if (request.presetId.isBlank()) return "preset-id-required"
                    if (request.presetName.isNotEmpty() &&
                        !BetaControlTimeModel.validPresetName(request.presetName)
                    ) return "preset-name-invalid"
                    if (request.jitterSeconds != null &&
                        request.jitterSeconds !in 0..BetaControlTimeModel.MAX_JITTER_SECONDS
                    ) return "jitter-out-of-range"
                    if (request.presetName.isEmpty() && request.jitterSeconds == null) {
                        return "preset-update-empty"
                    }
                }
            }
            BetaControlOperation.TIME_PRESET_DELETE ->
                if (request.presetId.isBlank()) return "preset-id-required"
            BetaControlOperation.TIME_RULE_CREATE, BetaControlOperation.TIME_RULE_UPDATE -> {
                if (request.presetId.isBlank()) return "preset-id-required"
                if (request.operation == BetaControlOperation.TIME_RULE_CREATE &&
                    request.copyFromRuleIndex != null
                ) {
                    // Copy form: CAS on the source rule, no fresh fields.
                    if (request.copyFromRuleIndex !in
                        0 until BetaControlTimeModel.MAX_RULES_PER_PRESET ||
                        request.expectedRuleToken.isBlank()
                    ) return "schedule-cas-required"
                } else if (request.operation == BetaControlOperation.TIME_RULE_UPDATE &&
                    (request.ruleIndex !in 0 until BetaControlTimeModel.MAX_RULES_PER_PRESET ||
                        request.expectedRuleToken.isBlank())
                ) return "schedule-cas-required"
                val copyForm = request.operation == BetaControlOperation.TIME_RULE_CREATE &&
                    request.copyFromRuleIndex != null
                if (!copyForm) {
                    if (!time.matches(request.startTime) || !time.matches(request.endTime)) {
                        return "schedule-time-invalid"
                    }
                    if (request.runMode !in BetaSelectorAllowlist.runModes ||
                        request.strategyId !in loadedStrategyIds ||
                        RunModeEnum.valueOf(request.runMode) !in
                        strategyModes[request.strategyId].orEmpty()
                    ) return "schedule-selection-invalid"
                    if (BetaControlTimeModel.parseDeckPos(request.deckPos) == null) {
                        return "deck-pos-invalid"
                    }
                    if (request.enabled == null) return "enabled-required"
                }
            }
            BetaControlOperation.TIME_RULE_DELETE -> {
                if (request.presetId.isBlank() ||
                    request.ruleIndex !in 0 until BetaControlTimeModel.MAX_RULES_PER_PRESET ||
                    request.expectedRuleToken.isBlank()
                ) return "schedule-cas-required"
            }
            else -> Unit
        }
        return null
    }

    /** Parameter validation for read-only / UI-only operations. */
    private fun validateSafeOperation(request: BetaControlRequest): String? = when (request.operation) {
        BetaControlOperation.OPEN_SETTINGS_TAB ->
            if (request.settingsTab in BetaControlOperation.settingsTabs) {
                null
            } else {
                "settings-tab-not-allowlisted"
            }
        BetaControlOperation.GET_CONFIG ->
            if (request.configKey.isEmpty() ||
                request.configKey in BetaControlConfigAllowlist.byKey
            ) {
                null
            } else {
                "config-key-not-allowlisted"
            }
        BetaControlOperation.STATISTICS ->
            if (request.statsMode !in setOf("", "summary", "filter", "both")) {
                "statistics-mode-invalid"
            } else {
                val filter = statisticsFilter(request)
                if (filter == null) {
                    "statistics-range-invalid"
                } else {
                    BetaControlStatistics.validate(filter)
                }
            }
        BetaControlOperation.TIME_PRESET_LIST, BetaControlOperation.TIME_RULE_LIST -> null
        BetaControlOperation.CARD_GROUP_GET, BetaControlOperation.CARD_GROUP_EXPORT ->
            if (BetaControlCardGroups.validGroupName(request.groupName)) {
                null
            } else {
                "card-group-name-invalid"
            }
        BetaControlOperation.PLUGIN_CONTROL_LIST ->
            if (request.pluginId.isNotBlank()) null else "plugin-id-required"
        else -> null
    }

    /** Builds the statistics filter from request fields, or null if unparseable. */
    fun statisticsFilter(request: BetaControlRequest): BetaControlStatistics.Filter? {
        val start = BetaControlStatistics.parseDateTime(request.statsStart) ?: return null
        val end = BetaControlStatistics.parseDateTime(request.statsEnd) ?: return null
        return BetaControlStatistics.Filter(
            startInclusive = start,
            endExclusive = end,
            strategyId = request.statsStrategyId,
            runMode = request.statsRunMode,
            nonSurrenderOnly = request.statsNonSurrenderOnly ?: false,
            knownSurrenderOnly = request.statsKnownSurrenderOnly ?: false,
            excludePractice = request.statsExcludePractice ?: false,
            result = request.statsResult,
        )
    }
}
