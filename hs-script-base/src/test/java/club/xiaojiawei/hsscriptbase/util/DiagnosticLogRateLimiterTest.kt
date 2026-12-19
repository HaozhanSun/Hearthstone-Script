package club.xiaojiawei.hsscriptbase.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DiagnosticLogRateLimiterTest {
    @Test
    fun `first event emits and repeats are summarized at the interval`() {
        val limiter = DiagnosticLogRateLimiter(intervalMs = 60_000)

        assertEquals(DiagnosticLogRateLimiter.Decision(true, 0), limiter.observe("candidate|pause", 1_000))
        assertFalse(limiter.observe("candidate|pause", 2_000).emit)
        assertFalse(limiter.observe("candidate|pause", 3_000).emit)
        assertEquals(DiagnosticLogRateLimiter.Decision(true, 2), limiter.observe("candidate|pause", 61_000))
        assertEquals(DiagnosticLogRateLimiter.Decision(true, 0), limiter.observe("candidate|pause", 121_000))
    }

    @Test
    fun `new state emits immediately and key count remains bounded`() {
        val limiter = DiagnosticLogRateLimiter(intervalMs = 10, maxKeys = 2)

        assertTrue(limiter.observe("state-a", 0).emit)
        assertTrue(limiter.observe("state-b", 0).emit)
        assertTrue(limiter.observe("state-c", 0).emit)
        assertEquals(DiagnosticLogRateLimiter.Decision(true, 0), limiter.observe("state-a", 1))
    }

    @Test
    fun `noise reduction is enabled for every release channel`() {
        assertTrue(DiagnosticLogChannelPolicy.betaNoiseReductionEnabled("beta"))
        assertTrue(DiagnosticLogChannelPolicy.betaNoiseReductionEnabled("release-candidate"))
        assertTrue(DiagnosticLogChannelPolicy.betaNoiseReductionEnabled("stable"))
        assertTrue(DiagnosticLogChannelPolicy.betaNoiseReductionEnabled(" STABLE "))
        assertFalse(DiagnosticLogChannelPolicy.betaNoiseReductionEnabled("nightly"))
        assertFalse(DiagnosticLogChannelPolicy.betaNoiseReductionEnabled(null))
    }
}
