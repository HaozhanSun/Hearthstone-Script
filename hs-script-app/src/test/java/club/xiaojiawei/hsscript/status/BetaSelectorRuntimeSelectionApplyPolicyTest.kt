package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BetaSelectorRuntimeSelectionApplyPolicyTest {
    @Test
    fun `each allowlisted strategy is prepared for Casual before controller publication`() {
        val productionStrategies = listOf(
            BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID to arrayOf(RunModeEnum.WILD, RunModeEnum.CASUAL),
            BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID to arrayOf(RunModeEnum.WILD, RunModeEnum.CASUAL),
            BetaSelectorAllowlist.PIRATE_DEMON_HUNTER_MCTS_ID to arrayOf(RunModeEnum.WILD, RunModeEnum.CASUAL),
        )

        productionStrategies.forEach { (strategyId, runModes) ->
            BetaSelectorRuntimeSelectionApplyPolicy.prioritizeMode(runModes, RunModeEnum.CASUAL)
            assertEquals(RunModeEnum.CASUAL, runModes[0], strategyId)
            assertEquals(listOf(RunModeEnum.CASUAL, RunModeEnum.WILD), runModes.toList(), strategyId)
        }
    }

    @Test
    fun `unsupported requested mode fails before strategy publication`() {
        val runModes = arrayOf(RunModeEnum.WILD)
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            BetaSelectorRuntimeSelectionApplyPolicy.prioritizeMode(runModes, RunModeEnum.CASUAL)
        }
        assertEquals(RunModeEnum.WILD, runModes[0])
    }

    @Test
    fun `already first mode remains stable`() {
        val runModes = arrayOf(RunModeEnum.CASUAL, RunModeEnum.WILD)
        BetaSelectorRuntimeSelectionApplyPolicy.prioritizeMode(runModes, RunModeEnum.CASUAL)
        assertEquals(listOf(RunModeEnum.CASUAL, RunModeEnum.WILD), runModes.toList())
    }

    @Test
    fun `Wild selection moves WILD first for each allowlisted strategy`() {
        val productionStrategies = listOf(
            BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID to arrayOf(RunModeEnum.CASUAL, RunModeEnum.WILD),
            BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID to arrayOf(RunModeEnum.CASUAL, RunModeEnum.WILD),
            BetaSelectorAllowlist.PIRATE_DEMON_HUNTER_MCTS_ID to arrayOf(RunModeEnum.CASUAL, RunModeEnum.WILD),
        )
        productionStrategies.forEach { (strategyId, modes) ->
            BetaSelectorRuntimeSelectionApplyPolicy.prioritizeMode(modes, RunModeEnum.WILD)
            assertEquals(listOf(RunModeEnum.WILD, RunModeEnum.CASUAL), modes.toList(), strategyId)
        }
    }
}
