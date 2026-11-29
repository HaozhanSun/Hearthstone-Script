package club.xiaojiawei.hsscript.status

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Keeps the Beta missing-client grace deadline independent of the synchronous
 * screen/process observation callback.  Once a handoff is accepted, the
 * deadline remains armed until that generation records a forced restart or is
 * explicitly cancelled by lifecycle/re-arm.
 */
internal class BetaMissingGameRecoveryDeadline(
    private val scheduler: ScheduledExecutorService,
    private val graceMs: Long = LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS,
    private val retryMs: Long = 10_000L,
    private val onFailure: (Throwable) -> Unit = {},
) {
    private val lock = Any()
    private var token = 0L
    private var future: ScheduledFuture<*>? = null

    fun cancel() {
        synchronized(lock) {
            cancelLocked()
        }
    }

    /** Cancel only the generation that owns [candidate]; preserve a newer arm. */
    fun cancelIfCurrent(candidate: Long): Boolean = synchronized(lock) {
        if (token != candidate) return@synchronized false
        cancelLocked()
        true
    }

    private fun cancelLocked() {
        token++
        future?.cancel(false)
        future = null
    }

    fun arm(
        handoffAtMs: Long,
        nowMs: Long,
        onDue: (Long) -> Unit,
    ): Long = synchronized(lock) {
        token++
        val armedToken = token
        future?.cancel(false)
        val initialDelayMs = (handoffAtMs + graceMs - nowMs).coerceAtLeast(0L)
        future = scheduler.scheduleWithFixedDelay(
            {
                val current = synchronized(lock) { token == armedToken }
                if (!current) return@scheduleWithFixedDelay
                try {
                    onDue(armedToken)
                } catch (error: Throwable) {
                    // A failed guarded attempt must not terminate the periodic
                    // deadline task; the next tick gets another final recheck.
                    onFailure(error)
                }
            },
            initialDelayMs,
            retryMs,
            TimeUnit.MILLISECONDS,
        )
        armedToken
    }

    /** The same boundary used by [arm]; exposed only for deterministic policy tests. */
    internal fun isDueForTest(handoffAtMs: Long, nowMs: Long): Boolean =
        nowMs >= handoffAtMs + graceMs

    fun isCurrent(candidate: Long): Boolean = synchronized(lock) { token == candidate }

    internal fun currentTokenForTest(): Long = synchronized(lock) { token }

    /**
     * Linearizes a final action with cancellation/re-arm. A caller that has
     * only checked [isCurrent] can still race a generation change; callers
     * entering the actual dispatch boundary must use this method instead.
     */
    fun <T> runIfCurrent(candidate: Long, action: () -> T): T? = synchronized(lock) {
        if (token != candidate) null else action()
    }

    fun scheduledForTest(): Boolean = synchronized(lock) {
        future?.let { !it.isDone && !it.isCancelled } == true
    }
}

/**
 * The production final-dispatch seam for a deadline-triggered restart. The
 * token lease is held across the actual MissingGameRestartDispatch call, so a
 * cancel/re-arm cannot invalidate the token after the final check but before
 * the Core restart request is reached.
 */
internal object BetaMissingGameRecoveryFinalDispatch {
    fun dispatch(
        deadline: BetaMissingGameRecoveryDeadline?,
        deadlineToken: Long?,
        channel: String?,
        stillAuthorized: () -> Boolean,
        gameAlive: () -> Boolean,
        beforeStarterChain: () -> Boolean = { true },
        requestRestart: (
            beforeStarterChain: () -> Boolean,
            afterRestartCompleted: () -> Unit,
        ) -> Boolean,
        onRestartCompleted: () -> Unit,
        onRestartAccepted: () -> Unit = {},
    ): MissingGameRestartDispatch.Result {
        val dispatch = {
            val result = MissingGameRestartDispatch.dispatch(
                channel = channel,
                stillAuthorized = stillAuthorized,
                gameAlive = gameAlive,
                beforeStarterChain = beforeStarterChain,
                requestRestart = requestRestart,
                onRestartCompleted = onRestartCompleted,
            )
            if (result == MissingGameRestartDispatch.Result.RESTART_REQUESTED) onRestartAccepted()
            result
        }
        if (deadlineToken == null) return dispatch()
        return deadline?.runIfCurrent(deadlineToken, dispatch)
            ?: MissingGameRestartDispatch.Result.BLOCKED
    }
}
