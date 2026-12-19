package club.xiaojiawei.hsscriptcardsdk.mcts

/** Evidence describes the current terminal state, without asserting why a thread was interrupted. */
data class ControllerTerminalEvidence(val gameIdentity: String, val outcome: String)

enum class ControllerTraceStage { CALLBACK, POST_CALLBACK, POST_DISPATCH_WAIT }

object ControllerCancellationTelemetry {
    fun details(
        decisionId: String?,
        stage: ControllerTraceStage,
        error: Throwable,
        turnEnded: Boolean,
        evidence: ControllerTerminalEvidence?,
        cancellation: PhaseCancellationEvidence? = null,
    ): Map<String, Any?> {
        val verified = evidence?.takeIf {
            it.gameIdentity.isNotBlank() && it.outcome in setOf("WON", "LOST", "CONCEDED")
        }
        val classification = when {
            error !is InterruptedException -> "UNEXPECTED_EXCEPTION"
            turnEnded && verified != null -> "INTERRUPTED_WITH_CONFIRMED_TERMINAL"
            cancellation != null -> "INTERRUPTED_WITH_MATCHED_PHASE_CANCELLATION"
            else -> "UNKNOWN_INTERRUPTION"
        }
        return mapOf(
            "decisionId" to decisionId,
            "executionStage" to stage.name,
            "exceptionClass" to error.javaClass.name,
            "interruptionClassification" to classification,
            "terminalEvidenceSource" to if (verified != null) "CURRENT_GAME_POWER_LOG" else null,
            "terminalGameIdentity" to verified?.gameIdentity,
            "terminalOutcome" to verified?.outcome,
            "turnEndedAtCatch" to turnEnded,
            "cancellationOrigin" to cancellation?.origin?.reason,
            "cancellationGameStart" to cancellation?.origin?.gameStart,
            "cancellationWarTurn" to cancellation?.origin?.warTurn,
            "cancellationThreadId" to cancellation?.threadId,
            "cancellationDispatchId" to cancellation?.dispatchId,
            "exceptionMessage" to error.message,
            "exceptionStack" to runCatching { error.stackTraceToString().take(4096) }.getOrNull(),
        )
    }
}
