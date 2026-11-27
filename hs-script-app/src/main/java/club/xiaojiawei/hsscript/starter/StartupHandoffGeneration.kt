package club.xiaojiawei.hsscript.starter

/**
 * Serializes a starter handoff generation across delayed retry callbacks.
 *
 * A restart invalidates the generation that scheduled the old callback before
 * the fresh starter chain is armed.  The synchronized check is deliberately a
 * small production seam so a queued callback cannot become a new launch merely
 * because the restart has already re-armed the final action gate.
 */
internal class StartupHandoffGeneration {
    private var generation = 0L

    @Synchronized
    fun begin(): Long {
        generation++
        return generation
    }

    @Synchronized
    fun invalidate(): Long {
        generation++
        return generation
    }

    @Synchronized
    fun isCurrent(candidate: Long): Boolean = generation == candidate

    /** Run a callback only while its captured generation is still current. */
    @Synchronized
    fun <T> ifCurrent(candidate: Long, callback: () -> T): T? {
        if (generation != candidate) return null
        return callback()
    }
}
