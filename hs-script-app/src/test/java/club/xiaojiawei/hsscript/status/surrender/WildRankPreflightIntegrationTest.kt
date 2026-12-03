package club.xiaojiawei.hsscript.status.surrender

import club.xiaojiawei.hsscript.status.ActionDispatchGate
import club.xiaojiawei.hsscript.status.DeckStrategyManager
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import java.awt.Rectangle
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Exercises rank evidence, the pre-mulligan barrier, and the real input consumer together. */
class WildRankPreflightIntegrationTest {
    @AfterEach
    fun reset() {
        MulliganRankDispatchBarrier.resetForTest()
        SurrenderPolicy.resetForNewGame()
    }

    @Test
    fun `Casual keeps its intentional rank-enforcement bypass`() {
        val previous = DeckStrategyManager.currentRunModeProperty.get()
        try {
            DeckStrategyManager.currentRunModeProperty.set(RunModeEnum.CASUAL)
            assertFalse(SurrenderPolicy.isRankEnforcementApplicable())
        } finally {
            DeckStrategyManager.currentRunModeProperty.set(previous)
        }
    }

    @Test
    fun `Wild is constructed rank-enforced mode`() {
        val previous = DeckStrategyManager.currentRunModeProperty.get()
        try {
            DeckStrategyManager.currentRunModeProperty.set(RunModeEnum.WILD)
            assertTrue(SurrenderPolicy.isRankEnforcementApplicable())
        } finally {
            DeckStrategyManager.currentRunModeProperty.set(previous)
        }
    }

    @Test
    fun `Wild exact five and ten allow gameplay while ineligible and unknown ranks surrender first`() {
        for (rank in listOf(5, 10)) {
            val ticket = MulliganRankDispatchBarrier.beginCurrentGame()
            val decision = RankEligibilityPolicy.evaluate(
                detection = evidence(rank),
                expectedMode = RunModeEnum.WILD.name,
                actualMode = RunModeEnum.WILD.name,
                expectedInWar = true,
                inWar = true,
                nowMs = NOW,
            )
            assertTrue(decision.eligible, "fresh Wild rank=$rank")
            assertTrue(MulliganRankDispatchBarrier.authorizeEligibleRank(ticket, rank))
            assertTrue(ActionDispatchGate.allowForState(
                action = "strategy.card.play",
                paused = false,
                working = true,
                currentSessionReady = true,
                rankBarrierState = MulliganRankDispatchBarrier.currentState(),
            ))
        }

        for (rank in listOf<Int?>(7, null)) {
            val ticket = MulliganRankDispatchBarrier.beginCurrentGame()
            val decision = RankEligibilityPolicy.evaluate(
                detection = rank?.let(::evidence),
                expectedMode = RunModeEnum.WILD.name,
                actualMode = RunModeEnum.WILD.name,
                expectedInWar = true,
                inWar = true,
                nowMs = NOW,
            )
            assertFalse(decision.eligible, "Wild rank=$rank must fail closed")
            val surrenderDecision = if (rank == null) SurrenderPolicy.unresolvedRankDecision(attempts = 3)
                else SurrenderPolicy.evaluateCurrentRank(rank)
            assertTrue(surrenderDecision!!.shouldSurrender)
            val capability = MulliganRankDispatchBarrier.requireSurrender(ticket)
            assertNotNull(capability)
            assertFalse(ActionDispatchGate.allowForState(
                action = "strategy.card.play",
                paused = false,
                working = true,
                currentSessionReady = true,
                rankBarrierState = MulliganRankDispatchBarrier.currentState(),
            ), "ordinary Wild input is blocked until mandatory surrender handling")
            assertTrue(ActionDispatchGate.allowForState(
                action = "surrender.request",
                paused = false,
                working = true,
                rankBarrierState = MulliganRankDispatchBarrier.currentState(),
                rankSurrenderRequestCapabilityValid = MulliganRankDispatchBarrier.isSurrenderCapabilityValid(capability),
            ))
        }

        assertTrue(ActionDispatchGate.allowForState(
            action = "matchmaking.start",
            paused = false,
            working = true,
            currentSessionReady = false,
            freshDeckSelectionStartReady = true,
            mandatoryRankSurrenderPending = true,
            rankBarrierState = MulliganRankDispatchBarrier.State.SURRENDER_REQUIRED,
        ), "rank preflight fences gameplay after entry but does not disable matchmaking itself")
    }

    private fun evidence(rank: Int) = CurrentRankDetector.Detection(
        rank = rank,
        tier = CurrentRankDetector.RankTier.SILVER,
        ocrText = rank.toString(),
        confidence = 0.99,
        captureBounds = Rectangle(10, 20, 80, 90),
        provider = "PADDLEX",
        capturedAtMs = NOW,
        agreementCount = 1,
    )

    private companion object {
        const val NOW = 50_000L
    }
}
