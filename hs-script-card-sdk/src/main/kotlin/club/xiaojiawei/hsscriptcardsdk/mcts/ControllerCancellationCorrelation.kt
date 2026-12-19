package club.xiaojiawei.hsscriptcardsdk.mcts

import java.util.concurrent.ConcurrentHashMap

/** Diagnostic context only. The phase owner records immediately before interrupting the target. */
data class PhaseCancellationOrigin(val reason: String, val gameStart: Long, val warTurn: Int)

data class PhaseCancellationEvidence(
    val origin: PhaseCancellationOrigin,
    val dispatchId: String,
    val threadId: Long,
    val recordedNanos: Long,
)

object ControllerCancellationCorrelation {
    private const val MAX_AGE_NANOS = 5_000_000_000L
    private class Scope(val gameStart: Long, val turn: Int, val dispatchId: String) {
        @Volatile var evidence: PhaseCancellationEvidence? = null
    }
    private val active = ConcurrentHashMap<Thread, Scope>()

    /** A missing or unusable context simply leaves the interruption unclassified. */
    fun open(gameStart: Long, turn: Int, dispatchId: String): AutoCloseable {
        val thread = Thread.currentThread()
        if (gameStart <= 0 || turn <= 0 || dispatchId.isBlank()) return AutoCloseable { }
        val scope = Scope(gameStart, turn, dispatchId)
        val previous = active.put(thread, scope)
        return AutoCloseable {
            if (previous == null) active.remove(thread, scope)
            else active.replace(thread, scope, previous)
        }
    }

    /** Called on the cancelling thread, immediately before the existing interrupt call. */
    fun beforeInterrupt(target: Thread, origin: PhaseCancellationOrigin?): PhaseCancellationEvidence? {
        val scope = active[target] ?: return null
        scope.evidence = null
        if (origin == null || origin.reason.isBlank() ||
            origin.gameStart != scope.gameStart || origin.warTurn != scope.turn) return null
        return PhaseCancellationEvidence(origin, scope.dispatchId, target.id, System.nanoTime()).also {
            scope.evidence = it
        }
    }

    fun interruptFailed(target: Thread, evidence: PhaseCancellationEvidence?) {
        val scope = active[target] ?: return
        if (scope.evidence === evidence) scope.evidence = null
    }

    internal fun isFresh(recordedNanos: Long, nowNanos: Long): Boolean =
        nowNanos - recordedNanos in 0..MAX_AGE_NANOS

    fun matching(dispatchId: String, gameStart: Long, turn: Int): PhaseCancellationEvidence? {
        val thread = Thread.currentThread()
        val scope = active[thread] ?: return null
        val evidence = scope.evidence ?: return null
        return evidence.takeIf {
            scope.dispatchId == dispatchId && it.dispatchId == dispatchId &&
                it.threadId == thread.id && it.origin.gameStart == gameStart &&
                it.origin.warTurn == turn && isFresh(it.recordedNanos, System.nanoTime())
        }
    }
}
