package club.xiaojiawei.hsscript.status.surrender

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import club.xiaojiawei.hsscriptbasestrategy.strategy.HsElementalMageMctsDeckStrategy
import club.xiaojiawei.hsscriptbasestrategy.strategy.HsPirateDemonHunterMctsGlobalPlanDeckStrategy
import club.xiaojiawei.hsscriptbasestrategy.strategy.HsPirateWarriorMctsDeckStrategy
import java.awt.Rectangle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Catalog visibility must not relax the independent pre-mulligan rank gate. */
class CasualStrategyCatalogRankPolicyTest {
    @Test
    fun `casual catalog exposes all requested mcts entries while preserving wild`() {
        val strategies = listOf(
            HsElementalMageMctsDeckStrategy(),
            HsPirateWarriorMctsDeckStrategy(),
            HsPirateDemonHunterMctsGlobalPlanDeckStrategy(),
        )
        val expectedIds = strategies.map { it.id() }.toSet()
        val catalog = strategies
            .flatMap { strategy -> strategy.runModes.map { runMode -> runMode to strategy } }
            .groupBy({ it.first }, { it.second })

        assertEquals(expectedIds, catalog[RunModeEnum.CASUAL].orEmpty().map { it.id() }.toSet())
        assertEquals(expectedIds, catalog[RunModeEnum.WILD].orEmpty().map { it.id() }.toSet())
        assertTrue(catalog[RunModeEnum.STANDARD].orEmpty().isEmpty())
        assertTrue(catalog[RunModeEnum.PRACTICE].orEmpty().isEmpty())

        val runtimePirateWarrior = catalog[RunModeEnum.CASUAL].orEmpty()
            .single { it.id() == HsPirateWarriorMctsDeckStrategy().id() }
        assertTrue(
            runtimePirateWarrior.name().startsWith("海盗战 V3.1 · build "),
            "the runtime Casual strategy dropdown must expose the bumped Pirate Warrior revision",
        )
    }

    @Test
    fun `casual mode still requires exact fresh rank five or ten before mulligan`() {
        val allowed = listOf(5, 10).map { rank -> evaluate(rank) }
        val denied = listOf(6, 9, null).map { rank -> evaluate(rank) }

        assertTrue(allowed.all { it.eligible }, "Casual rank 5/10 should retain the existing admission rule")
        assertFalse(denied.any { it.eligible }, "Casual selection must not bypass rank surrender protection")
    }

    private fun evaluate(rank: Int?): RankEligibilityPolicy.Decision =
        RankEligibilityPolicy.evaluate(
            detection = rank?.let {
                CurrentRankDetector.Detection(
                    rank = it,
                    tier = CurrentRankDetector.RankTier.SILVER,
                    ocrText = it.toString(),
                    confidence = 0.99,
                    captureBounds = Rectangle(10, 20, 80, 90),
                    provider = "PADDLEX",
                    capturedAtMs = NOW_MS,
                    agreementCount = 1,
                )
            },
            expectedMode = RunModeEnum.CASUAL.name,
            actualMode = RunModeEnum.CASUAL.name,
            expectedInWar = false,
            inWar = false,
            nowMs = NOW_MS,
        )

    private companion object {
        const val NOW_MS = 50_000L
    }
}
