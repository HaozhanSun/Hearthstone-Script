package club.xiaojiawei.hsscript.status

/**
 * Keeps a missing foreground window from turning one visual recovery probe
 * into a busy loop. Recovery itself must remain retryable: foreground ownership
 * can change without the lifecycle fingerprint changing.
 */
internal object ScreenRecoveryFocusRetryPolicy {
    /** A competing read-only recovery capture often owns this lock for under a second. */
    const val EVENT_QUEST_RETRY_CAPTURE_LOCK_WAIT_MS = 1_500L
    const val POST_RESULT_CAPTURE_LOCK_WAIT_MS = 2_500L

    enum class Decision {
        RETRY_LATER,
    }

    fun afterForegroundFailure(previousFailures: Int): Decision =
        Decision.RETRY_LATER

    /** Only bounded post-result and already-admitted quest retries may wait for a competing authorized capture. */
    fun captureLockWaitMillis(captureContext: String): Long =
        when (captureContext) {
            "EVENT_QUEST_RETRY" -> EVENT_QUEST_RETRY_CAPTURE_LOCK_WAIT_MS
            "POST_RESULT_SEQUENCE" -> POST_RESULT_CAPTURE_LOCK_WAIT_MS
            else -> 0L
        }
}
