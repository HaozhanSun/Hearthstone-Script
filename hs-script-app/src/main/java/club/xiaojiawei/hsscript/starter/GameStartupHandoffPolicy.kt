package club.xiaojiawei.hsscript.starter

import club.xiaojiawei.hsscriptbase.enums.ModeEnum

/**
 * Keeps the fast upstream startup path while filtering a one-sample Windows
 * process/window race at the handoff boundary.
 */
internal object GameStartupHandoffPolicy {
    const val REQUIRED_STABLE_OBSERVATIONS = 2
    const val PROCESS_LOSS_GRACE_MS = 5_000L
    const val POWER_LOG_STALL_RETRY_MS = 30_000L
    const val HANDSHAKE_TIMEOUT_RECHECK_MS = 60_000L

    data class State(
        val stableObservations: Int = 0,
        val lastObservedAtMs: Long? = null,
    )

    enum class Decision { WAIT, HANDOFF, RETRY }

    enum class HandshakeTimeoutDecision { CONTINUE_MONITORING }

    data class Evaluation(val state: State, val decision: Decision)

    /** HUB alone is not a stable game-session handshake; keep Battle.net alive until a later phase. */
    fun startupHandshakeConfirmed(inWar: Boolean, mode: ModeEnum?): Boolean =
        inWar || (mode != null && mode != ModeEnum.STARTUP && mode != ModeEnum.LOGIN && mode != ModeEnum.HUB)

    fun onHandshakeTimeout(startupConfirmed: Boolean): HandshakeTimeoutDecision =
        HandshakeTimeoutDecision.CONTINUE_MONITORING

    fun handshakeTimeoutRecheckDelayMs(): Long = HANDSHAKE_TIMEOUT_RECHECK_MS

    // The scheduled fixed delay already spaces Beta observations. Avoid sleeping
    // twice while the game process is absent.
    fun additionalPollDelayMs(betaChannel: Boolean, requestedMs: Int): Int =
        if (betaChannel) 0 else requestedMs.coerceAtLeast(0)

    fun observe(
        state: State,
        processAlive: Boolean,
        windowFound: Boolean,
        nowMs: Long,
    ): Evaluation {
        if (processAlive && windowFound) {
            val nextState = State(state.stableObservations + 1, nowMs)
            return Evaluation(
                nextState,
                if (nextState.stableObservations >= REQUIRED_STABLE_OBSERVATIONS) {
                    Decision.HANDOFF
                } else {
                    Decision.WAIT
                },
            )
        }

        val lastObservedAt = state.lastObservedAtMs
        if (lastObservedAt != null && nowMs - lastObservedAt < PROCESS_LOSS_GRACE_MS) {
            return Evaluation(state.copy(stableObservations = 0), Decision.WAIT)
        }
        return Evaluation(State(), if (lastObservedAt == null) Decision.WAIT else Decision.RETRY)
    }

    fun powerLogStallRetryDue(lastProgressAtMs: Long?, nowMs: Long): Boolean =
        lastProgressAtMs != null && nowMs - lastProgressAtMs >= POWER_LOG_STALL_RETRY_MS
}
