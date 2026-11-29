package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.status.surrender.MulliganRankDispatchBarrier
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BetaManualTestDeckSelectionPermitTest {
    @AfterEach
    fun reset() = BetaManualTestDeckSelectionPermit.resetForTest()

    @Test
    fun `preflight accepts only a fresh exact casual beta manual lease on the configured deck page`() {
        assertTrue(BetaManualTestDeckSelectionPermit.allows(validContext()))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(action = "matchmaking.start")))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(betaChannel = false)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(activeLease =
            validContext().activeLease!!.copy(startReserved = false))))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(activeLease =
            validContext().activeLease!!.copy(expiresAtEpochMs = 10_000L))))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(configuredMode = "RANKED")))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(strategyId = "other")))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(deckSlot = 2)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(expectedDeckSlot = 2)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(pid = null)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(hwnd = null)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(exactWindowVerified = false)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(freshForegroundSelector = false)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(paused = true)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(working = false)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(currentSessionReady = true)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(inWar = true)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(activeMatchmaking = true)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(terminal = true)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(rankBarrierPending = true)))
        assertFalse(BetaManualTestDeckSelectionPermit.allows(validContext().copy(nowEpochMs = 9_999L)))
    }

    @Test
    fun `dispatch permit is transaction scoped and bound to lease window strategy and age`() {
        val base = validContext()
        BetaManualTestDeckSelectionPermit.withPermit("request-1", "strategy-1", 1, 42, "hwnd-42", 10_000L) {
            assertTrue(BetaManualTestDeckSelectionPermit.isValid(base))
            assertFalse(BetaManualTestDeckSelectionPermit.isValid(base.copy(permitRequestId = "other")))
            assertFalse(BetaManualTestDeckSelectionPermit.isValid(base.copy(pid = 43)))
            assertFalse(BetaManualTestDeckSelectionPermit.isValid(base.copy(hwnd = "other")))
            assertFalse(BetaManualTestDeckSelectionPermit.isValid(base.copy(strategyId = "other")))
            assertFalse(BetaManualTestDeckSelectionPermit.isValid(base.copy(nowEpochMs = 18_001L)))
            assertFalse(BetaManualTestDeckSelectionPermit.isValid(base.copy(nowEpochMs = 9_999L)))
            assertFalse(BetaManualTestDeckSelectionPermit.isValid(base.copy(action = "matchmaking.start")))
        }
        assertFalse(BetaManualTestDeckSelectionPermit.isValid(base))
    }

    @Test
    fun `production consumer sequence authorizes exactly page then slot under current lease`() {
        val base = validContext()
        BetaManualTestDeckSelectionPermit.withPermit("request-1", "strategy-1", 1, 42, "hwnd-42", 10_000L) {
            val dispatched = mutableListOf<String>()
            assertFalse(ActionDispatchGate.allowsBetaManualTestDeckSelectionAction(
                base.copy(action = BetaManualTestDeckSelectionPermit.SLOT_ACTION),
            ), "slot action is out of order before page acceptance")
            val result = BetaManualTestDeckSelectionPermit.dispatchPageThenSlot(
                clickPage = { action ->
                    dispatched += action
                    ActionDispatchGate.allowsBetaManualTestDeckSelectionAction(base.copy(action = action))
                },
                clickSlot = { action ->
                    dispatched += action
                    ActionDispatchGate.allowsBetaManualTestDeckSelectionAction(base.copy(action = action))
                },
            )
            assertEquals(
                BetaManualTestDeckSelectionPermit.ClickSequenceResult(true, true),
                result,
            )
            assertEquals(
                listOf(
                    BetaManualTestDeckSelectionPermit.PAGE_ACTION,
                    BetaManualTestDeckSelectionPermit.SLOT_ACTION,
                ),
                dispatched,
            )
            assertFalse(ActionDispatchGate.allowsBetaManualTestDeckSelectionAction(
                base.copy(action = BetaManualTestDeckSelectionPermit.PAGE_ACTION),
            ), "completed sequence cannot repeat the page click")
            assertFalse(ActionDispatchGate.allowsBetaManualTestDeckSelectionAction(
                base.copy(action = "matchmaking.start"),
            ), "selector lease never authorizes Start")
            assertEquals(
                BetaManualTestDeckSelectionPermit.ClickSequenceResult(false, false),
                BetaManualTestDeckSelectionPermit.dispatchPageThenSlot(
                    clickPage = { error("completed permit must not dispatch a second page click") },
                    clickSlot = { error("completed permit must not dispatch a second slot click") },
                ),
            )
        }
    }

    @Test
    fun `production consumer rejects expired identity focus and runtime fences`() {
        val base = validContext()
        BetaManualTestDeckSelectionPermit.withPermit("request-1", "strategy-1", 1, 42, "hwnd-42", 10_000L) {
            val invalid = listOf(
                base.copy(nowEpochMs = 20_000L),
                base.copy(nowEpochMs = 18_001L),
                base.copy(pid = null),
                base.copy(pid = 43),
                base.copy(hwnd = null),
                base.copy(hwnd = "other"),
                base.copy(exactWindowVerified = false),
                base.copy(freshForegroundSelector = false),
                base.copy(paused = true),
                base.copy(working = false),
                base.copy(currentSessionReady = true),
                base.copy(inWar = true),
                base.copy(activeMatchmaking = true),
                base.copy(terminal = true),
                base.copy(rankBarrierPending = true),
                base.copy(betaChannel = false),
                base.copy(configuredMode = "RANKED"),
                base.copy(strategyId = "other"),
                base.copy(deckSlot = 2),
                base.copy(expectedDeckSlot = 2),
                base.copy(activeLease = base.activeLease!!.copy(startReserved = false)),
                base.copy(activeLease = base.activeLease!!.copy(expiresAtEpochMs = 10_000L)),
            )
            invalid.forEach { context ->
                assertFalse(
                    ActionDispatchGate.allowsBetaManualTestDeckSelectionAction(context),
                    "must reject invalid consumer context: $context",
                )
            }
        }
    }

    @Test
    fun `manual selector click remains behind the rank surrender barrier`() {
        assertFalse(ActionDispatchGate.allowForState(
            action = BetaManualTestDeckSelectionPermit.PAGE_ACTION,
            paused = false,
            working = true,
            rankBarrierState = MulliganRankDispatchBarrier.State.PENDING,
            currentSessionReady = false,
            betaManualTestDeckSelectionPermitValid = true,
        ))
    }

    private fun validContext() = BetaManualTestDeckSelectionPermit.Context(
            action = BetaManualTestDeckSelectionPermit.PAGE_ACTION,
        betaChannel = true,
        permitRequestId = "request-1",
        activeLease = BetaManualTestDeckSelectionPermit.Lease(
            requestId = "request-1",
            strategyId = "strategy-1",
            expiresAtEpochMs = 20_000L,
            startReserved = true,
        ),
        strategyId = "strategy-1",
        configuredMode = "CASUAL",
        deckSlot = 1,
        expectedDeckSlot = 1,
        pid = 42,
        hwnd = "hwnd-42",
        exactWindowVerified = true,
        freshForegroundSelector = true,
        paused = false,
        working = true,
        currentSessionReady = false,
        inWar = false,
        activeMatchmaking = false,
        terminal = false,
        rankBarrierPending = false,
        nowEpochMs = 10_000L,
        issuedAtEpochMs = 10_000L,
    )
}
