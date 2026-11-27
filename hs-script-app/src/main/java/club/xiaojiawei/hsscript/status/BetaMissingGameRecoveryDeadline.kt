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
            token++
            future?.cancel(false)
            future = null
        }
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

    fun isCurrent(candidate: Long): Boolean = synchronized(lock) { token == candidate }

    fun scheduledForTest(): Boolean = synchronized(lock) {
        future?.let { !it.isDone && !it.isCancelled } == true
    }
}
