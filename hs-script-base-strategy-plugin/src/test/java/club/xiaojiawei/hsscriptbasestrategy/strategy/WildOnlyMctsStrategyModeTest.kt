package club.xiaojiawei.hsscriptbasestrategy.strategy

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WildOnlyMctsStrategyModeTest {
    @Test
    fun `released pirate mcts entry points remain wild-first and support casual`() {
        val expected = setOf(RunModeEnum.CASUAL, RunModeEnum.WILD)

        assertEquals(expected, HsPirateWarriorMctsDeckStrategy().runModes.toSet())
        assertEquals(expected, HsPirateDemonHunterMctsGlobalPlanDeckStrategy().runModes.toSet())
    }

    @Test
    fun `standard mode cannot expose released pirate mcts entry points`() {
        val standardStrategies = listOf(
            HsPirateWarriorMctsDeckStrategy(),
            HsPirateDemonHunterMctsGlobalPlanDeckStrategy(),
        ).filter { RunModeEnum.STANDARD in it.runModes }

        assertFalse(standardStrategies.isNotEmpty())
    }

    @Test
    fun `pirate entries expose the current shared strategy revision`() {
        val revision = "V${PirateMctsStrategyVersion.REVISION} · build "
        assertEquals(
            true,
            HsPirateWarriorMctsDeckStrategy().name().contains(revision),
        )
        assertEquals(
            true,
            HsPirateDemonHunterMctsGlobalPlanDeckStrategy().name().contains(revision),
        )
        assertEquals("3.0", PirateMctsStrategyVersion.REVISION)
        assertEquals(
            true,
            HsPirateDemonHunterMctsGlobalPlanDeckStrategy().name().startsWith("海盗瞎 V3.0 · build "),
        )
        assertEquals(
            true,
            HsPirateWarriorMctsDeckStrategy().name().startsWith("海盗战 V3.0 · build "),
        )
    }

    @Test
    fun `casual and wild catalogs contain all three requested released mcts entries`() {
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
    }
}
