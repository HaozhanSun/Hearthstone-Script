package club.xiaojiawei.hsscriptcardsdk.mcts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ControllerCancellationTelemetryTest {
    private val proof = ControllerTerminalEvidence("42:local", "WON")

    @Test
    fun `confirmed terminal interruption retains correlation and stage`() {
        val details = ControllerCancellationTelemetry.details(
            "decision-1", ControllerTraceStage.CALLBACK, InterruptedException(), true, proof,
        )
        assertEquals("decision-1", details["decisionId"])
        assertEquals("CALLBACK", details["executionStage"])
        assertEquals("java.lang.InterruptedException", details["exceptionClass"])
        assertEquals("INTERRUPTED_WITH_CONFIRMED_TERMINAL", details["interruptionClassification"])
        assertEquals("CURRENT_GAME_POWER_LOG", details["terminalEvidenceSource"])
        assertEquals("42:local", details["terminalGameIdentity"])
        assertEquals("WON", details["terminalOutcome"])
    }

    @Test
    fun `missing invalid or premature evidence remains unknown`() {
        for ((ended, evidence) in listOf(
            true to null, true to ControllerTerminalEvidence("", "WON"),
            true to ControllerTerminalEvidence("42:local", "UNKNOWN"), false to proof,
        )) {
            val details = ControllerCancellationTelemetry.details(
                null, ControllerTraceStage.POST_CALLBACK, InterruptedException(), ended, evidence,
            )
            assertEquals("UNKNOWN_INTERRUPTION", details["interruptionClassification"])
            assertNull(details["decisionId"])
        }
    }

    @Test
    fun `other exceptions remain unexpected even with terminal proof`() {
        val details = ControllerCancellationTelemetry.details(
            "decision-2", ControllerTraceStage.POST_DISPATCH_WAIT, IllegalStateException(), true, proof,
        )
        assertEquals("UNEXPECTED_EXCEPTION", details["interruptionClassification"])
        assertEquals("java.lang.IllegalStateException", details["exceptionClass"])
    }
}
