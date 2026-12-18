package club.xiaojiawei.hsscript.status

data class BetaUiCommandRequest(
    val requestId: String,
    val operation: String,
    val processId: Long,
    val deploymentId: String,
    val expiresAtEpochMs: Long,
    val channel: String = "",
)

data class BetaUiCommandResponse(
    val requestId: String,
    val accepted: Boolean,
    val reason: String,
    val processId: Long,
    val deploymentId: String,
    val hwnd: Long? = null,
    val windowTitle: String? = null,
    val buildVersion: String? = null,
    val artifactId: String? = null,
    val buildTimestampPacific: String? = null,
    val appJarSha256: String? = null,
)

data class BetaUiRuntimeIdentity(
    val deploymentId: String,
    val buildVersion: String,
    val artifactId: String,
    val buildTimestampPacific: String,
    val appJarSha256: String,
)

object BetaUiCommandPolicy {
    const val SHOW_LOG = "SHOW_LOG"
    const val CAPTURE_WINDOW = "CAPTURE_WINDOW"

    fun validate(
        request: BetaUiCommandRequest,
        currentPid: Long,
        currentDeploymentId: String,
        nowEpochMs: Long,
        currentChannel: String = "",
    ): String? = when {
        request.operation !in setOf(SHOW_LOG, CAPTURE_WINDOW) -> "operation-not-allowlisted"
        request.channel.isNotBlank() && currentChannel.isNotBlank() &&
            request.channel != currentChannel -> "channel-identity-mismatch"
        request.processId != currentPid -> "process-id-mismatch"
        request.deploymentId.isBlank() || request.deploymentId != currentDeploymentId -> "deployment-id-mismatch"
        request.expiresAtEpochMs < nowEpochMs -> "request-expired"
        request.requestId.isBlank() -> "request-id-missing"
        else -> null
    }
}

object BetaUiCommandCodec {
    fun parse(text: String): BetaUiCommandRequest {
        val values = text.lineSequence().mapNotNull { line ->
            val split = line.indexOf('=')
            if (split <= 0) null else line.substring(0, split) to line.substring(split + 1)
        }.toMap()
        require(values["schema"] == "1") { "unsupported-schema" }
        return BetaUiCommandRequest(
            requestId = requireNotNull(values["requestId"]) { "request-id-missing" },
            operation = requireNotNull(values["operation"]) { "operation-missing" },
            processId = requireNotNull(values["processId"]) { "process-id-missing" }.toLong(),
            deploymentId = requireNotNull(values["deploymentId"]) { "deployment-id-missing" },
            expiresAtEpochMs = requireNotNull(values["expiresAtEpochMs"]) { "expiry-missing" }.toLong(),
            channel = values["channel"].orEmpty(),
        )
    }

    fun encode(response: BetaUiCommandResponse): String = listOf(
        "schema=1",
        "requestId=${response.requestId}",
        "accepted=${response.accepted}",
        "reason=${response.reason}",
        "processId=${response.processId}",
        "deploymentId=${response.deploymentId}",
        "hwnd=${response.hwnd ?: ""}",
        "windowTitle=${response.windowTitle.orEmpty()}",
        "buildVersion=${response.buildVersion.orEmpty()}",
        "artifactId=${response.artifactId.orEmpty()}",
        "buildTimestampPacific=${response.buildTimestampPacific.orEmpty()}",
        "appJarSha256=${response.appJarSha256.orEmpty()}",
    ).joinToString("\n", postfix = "\n")
}
