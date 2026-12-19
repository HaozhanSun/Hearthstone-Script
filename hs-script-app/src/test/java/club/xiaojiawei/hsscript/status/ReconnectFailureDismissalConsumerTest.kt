package club.xiaojiawei.hsscript.status

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReconnectFailureDismissalConsumerTest {
    @Test
    fun `fresh reconnect failure dismissal uses cleanup authority and probes afterward`() {
        val events = mutableListOf<String>()

        val requested = ReconnectFailureDismissalConsumer.dismissAndRequestFreshProbe(
            working = true,
            paused = false,
            inWar = false,
            exactFreshFailureCapture = true,
            terminalCleanupPending = true,
            terminalCleanupCapabilityValid = true,
            dismissDialog = { cleanupAuthorized ->
                events += "dismiss-known-dialog:cleanup=$cleanupAuthorized"
                true
            },
            requestFreshProbe = { events += "fresh-authorized-capture" },
        )

        assertTrue(requested)
        assertEquals(
            listOf("dismiss-known-dialog:cleanup=true", "fresh-authorized-capture"),
            events,
        )
    }

    @Test
    fun `lost result cleanup authority is the only permit used for exact modal dismissal`() {
        val evidence = club.xiaojiawei.hsscript.status.surrender.CurrentGameSurrenderTerminalEvidence(
            gameIdentity = "current-game:self",
            ownEntityId = "self",
            opponentEntityId = "opponent",
            ownPlayState = "LOST",
            opponentPlayState = "WON",
            finalGameOver = true,
            complete = true,
        )
        val guard = club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
        guard.resetForTest()
        try {
            val capability = guard.authorizeCurrentGameResultCleanup(evidence)
            assertTrue(guard.isTerminalCleanupPending())
            assertTrue(guard.isTerminalCleanupCapabilityValid(capability))

            var dispatchedWithCapability = false
            val requested = ReconnectFailureDismissalConsumer.dismissAndRequestFreshProbe(
                working = true,
                paused = false,
                inWar = false,
                exactFreshFailureCapture = true,
                terminalCleanupPending = guard.isTerminalCleanupPending(),
                terminalCleanupCapabilityValid = guard.isTerminalCleanupCapabilityValid(capability),
                dismissDialog = { cleanupAuthorized ->
                    dispatchedWithCapability = cleanupAuthorized && guard.isTerminalCleanupCapabilityValid(capability)
                    dispatchedWithCapability
                },
                requestFreshProbe = {},
            )

            assertTrue(requested)
            assertTrue(dispatchedWithCapability)
            assertTrue(guard.isTerminalCleanupPending(), "dialog dismissal must not clear the destination fence")
        } finally {
            guard.resetForTest()
        }
    }

    @Test
    fun `dismissal consumer retains cleanup fence when dispatch is rejected or proof is missing`() {
        val cases = listOf(
            Triple(false, false, false) to (true to true),
            Triple(true, true, false) to (true to true),
            Triple(true, false, true) to (true to true),
            Triple(true, false, false) to (false to true),
            Triple(true, false, false) to (true to false),
        )
        cases.forEach { (runtime, authority) ->
            var calls = 0
            assertFalse(
                ReconnectFailureDismissalConsumer.dismissAndRequestFreshProbe(
                    working = runtime.first,
                    paused = runtime.second,
                    inWar = runtime.third,
                    exactFreshFailureCapture = authority.first,
                    terminalCleanupPending = true,
                    terminalCleanupCapabilityValid = authority.second,
                    dismissDialog = { calls++; true },
                    requestFreshProbe = { calls++ },
                ),
            )
            assertEquals(0, calls)
        }

        var probeCalls = 0
        assertFalse(
            ReconnectFailureDismissalConsumer.dismissAndRequestFreshProbe(
                working = true,
                paused = false,
                inWar = false,
                exactFreshFailureCapture = true,
                terminalCleanupPending = true,
                terminalCleanupCapabilityValid = true,
                dismissDialog = { false },
                requestFreshProbe = { probeCalls++ },
            ),
        )
        assertEquals(0, probeCalls, "a rejected native click must not be logged as applied or trigger a postcheck")
    }
}
