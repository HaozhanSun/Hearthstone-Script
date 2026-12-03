package club.xiaojiawei.hsscript.status

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ScreenRecoveryFocusRetryPolicyTest {
    @Test
    fun `post-result capture waits boundedly for a competing authorized foreground transaction`() {
        assertEquals(
            1_500L,
            ScreenRecoveryFocusRetryPolicy.captureLockWaitMillis("EVENT_QUEST_RETRY"),
        )
        assertEquals(
            2_500L,
            ScreenRecoveryFocusRetryPolicy.captureLockWaitMillis("POST_RESULT_SEQUENCE"),
        )
        assertEquals(0L, ScreenRecoveryFocusRetryPolicy.captureLockWaitMillis("screen-recovery"))

        val processId = 89_904
        val hwnd = "post-result-focus-lock-fixture"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            StartupModeEntryDispatchPolicy.dispatchTraditionalBattleIfReady(
                chooserProofFresh = true,
                paused = false,
                processId = processId,
                hwnd = hwnd,
            ) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                true
            }
        }
        holder.start()
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertNull(StartupModeEntryDispatchPolicy.withRecoveryCapture(processId, hwnd) { "must-not-overlap" })
            Thread { Thread.sleep(350); release.countDown() }.start()
            val startedAt = System.nanoTime()
            val freshAuthorizedFrame = StartupModeEntryDispatchPolicy.withRecoveryCapture(
                processId,
                hwnd,
                waitMillis = ScreenRecoveryFocusRetryPolicy.captureLockWaitMillis("POST_RESULT_SEQUENCE"),
            ) { "fresh-authorized-pixels" }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertEquals("fresh-authorized-pixels", freshAuthorizedFrame)
            assertTrue(elapsedMs >= 250L, "capture waits until the competing transaction releases: ${elapsedMs}ms")
            assertTrue(elapsedMs < ScreenRecoveryFocusRetryPolicy.POST_RESULT_CAPTURE_LOCK_WAIT_MS)
        } finally {
            release.countDown()
            holder.join(1_000)
        }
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
