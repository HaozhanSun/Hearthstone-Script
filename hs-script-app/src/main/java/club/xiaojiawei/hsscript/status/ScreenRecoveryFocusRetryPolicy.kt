package club.xiaojiawei.hsscript.status

/**
 * Keeps a missing foreground window from turning one visual recovery probe
 * into a busy loop. Recovery itself must remain retryable: foreground ownership
 * can change without the lifecycle fingerprint changing.
 */
internal object ScreenRecoveryFocusRetryPolicy {
    /** A competing read-only recovery capture often owns this lock for under a second. */
    const val EVENT_QUEST_RETRY_CAPTURE_LOCK_WAIT_MS = 1_500L

    enum class Decision {
        RETRY_LATER,
    }

    fun afterForegroundFailure(previousFailures: Int): Decision =
        Decision.RETRY_LATER

    /** Only the already-admitted event-quest retry waits; other probes keep their existing fail-fast behavior. */
    fun captureLockWaitMillis(captureContext: String): Long =
        if (captureContext == "EVENT_QUEST_RETRY") EVENT_QUEST_RETRY_CAPTURE_LOCK_WAIT_MS else 0L
}
