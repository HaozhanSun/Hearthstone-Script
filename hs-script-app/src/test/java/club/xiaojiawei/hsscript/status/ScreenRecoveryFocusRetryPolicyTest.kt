package club.xiaojiawei.hsscript.status

import kotlin.test.Test
import kotlin.test.assertEquals

class ScreenRecoveryFocusRetryPolicyTest {
    @Test
    fun `event quest retry gets a short bounded capture lock wait while other probes remain fail fast`() {
        assertEquals(
            1_500L,
            ScreenRecoveryFocusRetryPolicy.captureLockWaitMillis("EVENT_QUEST_RETRY"),
        )
        assertEquals(0L, ScreenRecoveryFocusRetryPolicy.captureLockWaitMillis("screen-recovery"))
    }

    @Test
    fun `foreground recovery remains retryable without pausing the worker`() {
        assertEquals(
            ScreenRecoveryFocusRetryPolicy.Decision.RETRY_LATER,
            ScreenRecoveryFocusRetryPolicy.afterForegroundFailure(0),
        )
        assertEquals(
            ScreenRecoveryFocusRetryPolicy.Decision.RETRY_LATER,
            ScreenRecoveryFocusRetryPolicy.afterForegroundFailure(1),
        )
        assertEquals(
            ScreenRecoveryFocusRetryPolicy.Decision.RETRY_LATER,
            ScreenRecoveryFocusRetryPolicy.afterForegroundFailure(2),
        )
        assertEquals(
            ScreenRecoveryFocusRetryPolicy.Decision.RETRY_LATER,
            ScreenRecoveryFocusRetryPolicy.afterForegroundFailure(20),
        )
    }
}
