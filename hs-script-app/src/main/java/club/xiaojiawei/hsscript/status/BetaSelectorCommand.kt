package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum

/**
 * Small, line-oriented local IPC protocol for the Beta selector command.
 *
 * This is deliberately separate from strategy-refresh.request. Refresh queues
 * a plugin catalog update at a turn boundary; this command changes the user
 * selection only after the strict idle/paused gate has passed and returns a
 * readback acknowledgement.
 */
data class BetaSelectorRuntimeIdentity(
    val channel: String,
    val version: String,
    val buildTimestampPacific: String,
    val artifactId: String,
    val deploymentId: String,
)

data class BetaSelectorRequest(
    val requestId: String,
    val identity: BetaSelectorRuntimeIdentity,
    val runMode: String,
    val strategyId: String,
    val expiresAtEpochMs: Long = Long.MAX_VALUE,
    val operation: String = BetaSelectorOperation.SELECT,
    val manualTestLeaseExpiresAtEpochMs: Long? = null,
)

data class BetaSelectorStrategyDescriptor(
    val id: String,
    val name: String,
    val runModes: Set<RunModeEnum>,
)

data class BetaSelectorSafeState(
    val paused: Boolean,
    val working: Boolean,
    val gameAlive: Boolean,
    val currentSessionReady: Boolean,
    val inWar: Boolean,
    val activeMatchmaking: Boolean,
    val scheduleOverrideActive: Boolean,
    val manualTestLeaseActive: Boolean = false,
    val manualTestLeaseExpiresAtEpochMs: Long? = null,
    val manualTestLeaseRunMode: String? = null,
    val manualTestLeaseStrategyId: String? = null,
    val manualTestStartAvailable: Boolean = false,
)

data class BetaSelectorReadback(
    val identity: BetaSelectorRuntimeIdentity,
    val runMode: String?,
    val strategyId: String?,
    val strategyName: String?,
    val state: String,
    val manualTestLeaseState: String = BetaSelectorManualLeaseState.NONE,
    val manualTestLeaseExpiresAtEpochMs: Long? = null,
    val paused: Boolean = true,
)

data class BetaSelectorResponse(
    val requestId: String,
    val accepted: Boolean,
    val reason: String,
    val readback: BetaSelectorReadback,
)

object BetaSelectorAllowlist {
    const val ELEMENTAL_MAGE_MCTS_ID = "e71234fa-12-elemental-mage-mcts-v1-2-9b1f-4d29-8f4f"
    const val PIRATE_WARRIOR_MCTS_ID = "e71234fa-8-pirate-warrior-mcts-9b1f-4d29-8f4f"
    const val PIRATE_DEMON_HUNTER_MCTS_ID = "e71234fa-7-pirate-demon-hunter-mcts-global-plan-2f0f-4d4d-a5cf"

    val strategyIds: Set<String> = setOf(
        ELEMENTAL_MAGE_MCTS_ID,
        PIRATE_WARRIOR_MCTS_ID,
        PIRATE_DEMON_HUNTER_MCTS_ID,
    )

    const val CASUAL_MODE = "CASUAL"
    const val WILD_MODE = "WILD"
    val runModes: Set<String> = setOf(CASUAL_MODE, WILD_MODE)
}

object BetaSelectorOperation {
    const val SELECT = "SELECT"
    const val CANCEL_MANUAL_TEST_LEASE = "CANCEL_MANUAL_TEST_LEASE"
    const val RESUME_MANUAL_TEST = "RESUME_MANUAL_TEST"
    const val PAUSE_MANUAL_TEST = "PAUSE_MANUAL_TEST"
    val values: Set<String> = setOf(SELECT, CANCEL_MANUAL_TEST_LEASE, RESUME_MANUAL_TEST, PAUSE_MANUAL_TEST)
}

object BetaSelectorManualLeaseState {
    const val NONE = "NONE"
    const val ACTIVE = "ACTIVE"
    const val EXPIRED_PENDING_RESTORE = "EXPIRED_PENDING_RESTORE"
}

object BetaSelectorCommandCodec {
    const val SCHEMA = "1"
    private const val MAX_REQUEST_BYTES = 16 * 1024
    private val KEY_PATTERN = Regex("[A-Za-z][A-Za-z0-9]*")

    fun parseRequest(content: String): BetaSelectorRequest {
        require(content.toByteArray(Charsets.UTF_8).size <= MAX_REQUEST_BYTES) { "request-too-large" }
        val fields = linkedMapOf<String, String>()
        content.lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val separator = line.indexOf('=')
            require(separator > 0) { "malformed-request-line" }
            val key = line.substring(0, separator)
            val value = line.substring(separator + 1)
            require(KEY_PATTERN.matches(key)) { "malformed-request-key" }
            require(value.length <= 512 && !value.contains('\r') && !value.contains('\n')) {
                "malformed-request-value"
            }
            require(fields.put(key, value) == null) { "duplicate-request-field" }
        }
        val required = setOf(
            "schema", "requestId", "channel", "version", "buildTimestampPacific",
            "artifactId", "deploymentId", "runMode", "strategyId", "expiresAtEpochMs",
            "operation", "manualTestLeaseExpiresAtEpochMs",
        )
        require(fields.keys == required) { "unexpected-request-fields" }
        require(fields["schema"] == SCHEMA) { "unsupported-schema" }
        val requestId = fields.getValue("requestId")
        require(requestId.matches(Regex("[A-Za-z0-9-]{1,80}"))) { "invalid-request-id" }
        val expiresAtEpochMs = fields.getValue("expiresAtEpochMs").toLongOrNull()
        require(expiresAtEpochMs != null && expiresAtEpochMs > 0) { "invalid-request-expiry" }
        val operation = fields.getValue("operation")
        require(operation in BetaSelectorOperation.values) { "unsupported-operation" }
        val runMode = fields.getValue("runMode")
        val strategyId = fields.getValue("strategyId")
        val manualTestLeaseExpiresAtEpochMs = fields.getValue("manualTestLeaseExpiresAtEpochMs")
            .takeIf { it.isNotBlank() }
            ?.toLongOrNull()
        require(fields.getValue("manualTestLeaseExpiresAtEpochMs").isBlank() ||
            manualTestLeaseExpiresAtEpochMs != null && manualTestLeaseExpiresAtEpochMs > 0
        ) { "invalid-manual-test-lease-expiry" }
        if (operation == BetaSelectorOperation.SELECT ||
            operation == BetaSelectorOperation.RESUME_MANUAL_TEST ||
            operation == BetaSelectorOperation.PAUSE_MANUAL_TEST
        ) {
            require(runMode.isNotBlank() && strategyId.isNotBlank()) { "selection-fields-required" }
            if (operation != BetaSelectorOperation.SELECT) {
                require(manualTestLeaseExpiresAtEpochMs == null) { "action-lease-expiry-forbidden" }
            }
        } else {
            require(runMode.isBlank() && strategyId.isBlank()) { "cancel-selection-fields-forbidden" }
            require(manualTestLeaseExpiresAtEpochMs == null) { "cancel-lease-expiry-forbidden" }
        }
        return BetaSelectorRequest(
            requestId = requestId,
            identity = BetaSelectorRuntimeIdentity(
                channel = fields.getValue("channel"),
                version = fields.getValue("version"),
                buildTimestampPacific = fields.getValue("buildTimestampPacific"),
                artifactId = fields.getValue("artifactId"),
                deploymentId = fields.getValue("deploymentId"),
            ),
            runMode = runMode,
            strategyId = strategyId,
            expiresAtEpochMs = expiresAtEpochMs,
            operation = operation,
            manualTestLeaseExpiresAtEpochMs = manualTestLeaseExpiresAtEpochMs,
        )
    }

    fun encodeRequest(request: BetaSelectorRequest): String = buildString {
        appendLine("schema=$SCHEMA")
        appendLine("requestId=${request.requestId}")
        appendLine("channel=${request.identity.channel}")
        appendLine("version=${request.identity.version}")
        appendLine("buildTimestampPacific=${request.identity.buildTimestampPacific}")
        appendLine("artifactId=${request.identity.artifactId}")
        appendLine("deploymentId=${request.identity.deploymentId}")
        appendLine("runMode=${request.runMode}")
        appendLine("strategyId=${request.strategyId}")
        appendLine("expiresAtEpochMs=${request.expiresAtEpochMs}")
        appendLine("operation=${request.operation}")
        appendLine("manualTestLeaseExpiresAtEpochMs=${request.manualTestLeaseExpiresAtEpochMs ?: ""}")
    }

    fun encodeResponse(response: BetaSelectorResponse): String = buildString {
        appendLine("schema=$SCHEMA")
        appendLine("requestId=${response.requestId}")
        appendLine("accepted=${response.accepted}")
        appendLine("reason=${response.reason}")
        appendLine("channel=${response.readback.identity.channel}")
        appendLine("version=${response.readback.identity.version}")
        appendLine("buildTimestampPacific=${response.readback.identity.buildTimestampPacific}")
        appendLine("artifactId=${response.readback.identity.artifactId}")
        appendLine("deploymentId=${response.readback.identity.deploymentId}")
        appendLine("runMode=${response.readback.runMode ?: ""}")
        appendLine("strategyId=${response.readback.strategyId ?: ""}")
        appendLine("strategyName=${response.readback.strategyName ?: ""}")
        appendLine("state=${response.readback.state}")
        appendLine("manualTestLeaseState=${response.readback.manualTestLeaseState}")
        appendLine("manualTestLeaseExpiresAtEpochMs=${response.readback.manualTestLeaseExpiresAtEpochMs ?: ""}")
        appendLine("paused=${response.readback.paused}")
    }
}
