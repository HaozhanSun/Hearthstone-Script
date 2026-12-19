package club.xiaojiawei.hsscript.status

import java.util.concurrent.TimeUnit

/** Synchronous, probe-local diagnostics. No timing value participates in capture decisions. */
internal object ResultCapturePhaseTrace {
    enum class Phase { LOCK_WAIT, FOREGROUND_SETTLE, SCREEN_CAPTURE, FOREGROUND_RELEASE, SAVE, AUTHORIZATION }

    data class Snapshot(val probeId: Long, val nanos: Map<Phase, Long>) {
        fun format(): String = Phase.entries.joinToString(" ") { phase ->
            val name = when (phase) {
                Phase.LOCK_WAIT -> "captureLockWaitMs"
                Phase.FOREGROUND_SETTLE -> "foregroundSettleMs"
                Phase.SCREEN_CAPTURE -> "screenCaptureMs"
                Phase.FOREGROUND_RELEASE -> "foregroundReleaseMs"
                Phase.SAVE -> "captureSaveMs"
                Phase.AUTHORIZATION -> "captureAuthorizationMs"
            }
            "$name=${nanos[phase]?.let(TimeUnit.NANOSECONDS::toMillis)?.toString() ?: "NA"}"
        }
    }

    private class Trace {
        val nanos = mutableMapOf<Phase, Long>()
    }

    private val current = ThreadLocal<Trace?>()

    fun <T> probe(probeId: Long, block: () -> T): Pair<T, Snapshot> {
        val previous = current.get()
        val trace = Trace()
        current.set(trace)
        return try {
            block() to Snapshot(probeId, trace.nanos.toMap())
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    fun start(): Long = if (current.get() != null) System.nanoTime() else 0L

    fun finish(phase: Phase, started: Long) {
        if (started == 0L) return
        val trace = current.get() ?: return
        trace.nanos[phase] = (trace.nanos[phase] ?: 0L) + (System.nanoTime() - started).coerceAtLeast(0L)
    }

    fun <T> measure(phase: Phase, block: () -> T): T {
        val started = start()
        return try {
            block()
        } finally {
            finish(phase, started)
        }
    }
}
