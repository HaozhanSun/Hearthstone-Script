package club.xiaojiawei.hsscript.status

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BetaScheduledDeckSelectionPermitTest {
    @AfterEach
    fun reset() = BetaScheduledDeckSelectionPermit.resetForTest()

    @Test
    fun `scheduled pre-session authority is limited to fresh exact WILD or CASUAL deck page and slot`() {
        val base = validContext()
        assertTrue(BetaScheduledDeckSelectionPermit.withPermit(base) {
            assertTrue(BetaScheduledDeckSelectionPermit.isValid(base))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(betaChannel = false)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(action = "matchmaking.start")))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(action = "matchmaking.select-deck")))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(strategyId = "other")))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(configuredMode = "STANDARD")))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(deckSlot = 2)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(pid = 43)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(hwnd = "other")))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(exactWindowVerified = false)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(freshForegroundSelector = false)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(paused = true)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(working = false)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(currentSessionReady = true)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(freshOnlineMenuReady = true)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(activeGame = true)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(activeMatchmaking = true)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(terminal = true)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(rankBarrierPending = true)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(nowEpochMs = 18_001L)))
            assertEquals(
                BetaScheduledDeckSelectionPermit.ClickSequenceResult(true, true),
                BetaScheduledDeckSelectionPermit.dispatchPageThenSlot(
                    clickPage = { action ->
                        assertEquals(BetaScheduledDeckSelectionPermit.PAGE_ACTION, action)
                        BetaScheduledDeckSelectionPermit.isValid(base.copy(action = action))
                    },
                    clickSlot = { action ->
                        assertEquals(BetaScheduledDeckSelectionPermit.SLOT_ACTION, action)
                        BetaScheduledDeckSelectionPermit.isValid(base.copy(action = action))
                    },
                ),
            )
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(action = BetaScheduledDeckSelectionPermit.PAGE_ACTION)))
            assertFalse(BetaScheduledDeckSelectionPermit.isValid(base.copy(action = "matchmaking.start")))
            true
        } ?: false)
    }

    @Test
    fun `scheduled deck permit cannot satisfy start proof or authorize other startup input`() {
        for (mode in listOf("WILD", "CASUAL")) {
            assertTrue(BetaScheduledDeckSelectionPermit.withPermit(validContext(mode = mode)) { true } ?: false)
        }
        for (action in listOf(
            BetaScheduledDeckSelectionPermit.PAGE_ACTION,
            BetaScheduledDeckSelectionPermit.SLOT_ACTION,
            "matchmaking.start",
            "matchmaking.select-deck",
            "mouse.left",
        )) {
            val allowed = StartupInputAuthorizationPolicy.allows(
                action = action,
                currentSessionReady = false,
                freshOnlineMenuReady = false,
                betaScheduledDeckSelectionPermitValid = true,
            )
            assertEquals(action in setOf(
                BetaScheduledDeckSelectionPermit.PAGE_ACTION,
                BetaScheduledDeckSelectionPermit.SLOT_ACTION,
            ), allowed, "unexpected startup authorization for $action")
        }
    }

    private fun validContext(mode: String = "WILD") = BetaScheduledDeckSelectionPermit.Context(
        action = BetaScheduledDeckSelectionPermit.PAGE_ACTION,
        betaChannel = true,
        strategyId = "scheduled-strategy",
        configuredMode = mode,
        deckSlot = 1,
        expectedDeckSlot = 1,
        pid = 42,
        hwnd = "hwnd-42",
        exactWindowVerified = true,
        freshForegroundSelector = true,
        paused = false,
        working = true,
        currentSessionReady = false,
        freshOnlineMenuReady = false,
        activeGame = false,
        activeMatchmaking = false,
        terminal = false,
        rankBarrierPending = false,
        nowEpochMs = 10_000L,
    )
}
