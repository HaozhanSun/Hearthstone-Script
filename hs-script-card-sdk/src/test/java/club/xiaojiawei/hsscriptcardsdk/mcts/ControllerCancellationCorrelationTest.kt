package club.xiaojiawei.hsscriptcardsdk.mcts

import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ControllerCancellationCorrelationTest {
    @Test fun `matching requires same thread dispatch game and turn`() {
        val scope = ControllerCancellationCorrelation.open(42, 3, "dispatch")
        try {
            val origin = PhaseCancellationOrigin("GAME_TURN_MAIN_END", 42, 3)
            val evidence = ControllerCancellationCorrelation.beforeInterrupt(Thread.currentThread(), origin)
            assertEquals(evidence, ControllerCancellationCorrelation.matching("dispatch", 42, 3))
            assertNull(ControllerCancellationCorrelation.matching("other", 42, 3))
            assertNull(ControllerCancellationCorrelation.matching("dispatch", 43, 3))
            assertNull(ControllerCancellationCorrelation.matching("dispatch", 42, 4))
            val other = AtomicReference<PhaseCancellationEvidence?>()
            Thread { other.set(ControllerCancellationCorrelation.matching("dispatch", 42, 3)) }
                .also { it.start(); it.join() }
            assertNull(other.get())
            ControllerCancellationCorrelation.interruptFailed(Thread.currentThread(), evidence)
            assertNull(ControllerCancellationCorrelation.matching("dispatch", 42, 3))
            ControllerCancellationCorrelation.beforeInterrupt(Thread.currentThread(), origin.copy(warTurn = 4))
            assertNull(ControllerCancellationCorrelation.matching("dispatch", 42, 3))
        } finally { scope.close() }
        assertNull(ControllerCancellationCorrelation.matching("dispatch", 42, 3))
    }

    @Test fun `freshness is bounded and future evidence is rejected`() {
        assertTrue(ControllerCancellationCorrelation.isFresh(100, 5_000_000_100))
        assertFalse(ControllerCancellationCorrelation.isFresh(100, 5_000_000_101))
        assertFalse(ControllerCancellationCorrelation.isFresh(100, 99))
    }

    @Test fun `classification preserves exception and never confirms action`() {
        val scope = ControllerCancellationCorrelation.open(42, 3, "dispatch")
        try {
            ControllerCancellationCorrelation.beforeInterrupt(
                Thread.currentThread(), PhaseCancellationOrigin("GAME_TURN_MAIN_END", 42, 3),
            )
            val matched = ControllerCancellationCorrelation.matching("dispatch", 42, 3)
            val details = ControllerCancellationTelemetry.details(
                "decision", ControllerTraceStage.CALLBACK, InterruptedException("original"), false, null, matched,
            )
            assertEquals("INTERRUPTED_WITH_MATCHED_PHASE_CANCELLATION", details["interruptionClassification"])
            assertEquals("dispatch", details["cancellationDispatchId"])
            assertEquals("original", details["exceptionMessage"])
            assertEquals("java.lang.InterruptedException", details["exceptionClass"])
            assertNull(details["terminalOutcome"])
            assertNull(details["outcome"])
            val unexpected = ControllerCancellationTelemetry.details(
                null, ControllerTraceStage.CALLBACK, IllegalStateException(), true, null, matched,
            )
            assertEquals("UNEXPECTED_EXCEPTION", unexpected["interruptionClassification"])
            ControllerCancellationCorrelation.beforeInterrupt(Thread.currentThread(), null)
            val unknown = ControllerCancellationTelemetry.details(
                null, ControllerTraceStage.CALLBACK, InterruptedException(), true, null,
                ControllerCancellationCorrelation.matching("dispatch", 42, 3),
            )
            assertEquals("UNKNOWN_INTERRUPTION", unknown["interruptionClassification"])
        } finally { scope.close() }
    }
}
