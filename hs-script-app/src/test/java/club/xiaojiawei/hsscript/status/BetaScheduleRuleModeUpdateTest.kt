package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.WorkTime
import club.xiaojiawei.hsscript.bean.WorkTimeRule
import club.xiaojiawei.hsscript.bean.WorkTimeRuleSet
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BetaScheduleRuleModeUpdateTest {
    private val rules = listOf(
        WorkTimeRule(WorkTime("00:00", "00:00"), emptySet(), RunModeEnum.WILD, "first", setOf(1), true),
        WorkTimeRule(WorkTime("00:00", "00:00"), emptySet(), RunModeEnum.WILD,
            BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID, setOf(2), true),
        WorkTimeRule(WorkTime("00:00", "00:00"), emptySet(), RunModeEnum.STANDARD, "third", setOf(3), false),
    )
    private val preset = WorkTimeRuleSet("预设3", rules, id = "preset-three")
    private val request = BetaSelectorRequest(
        requestId = "schedule-update",
        identity = BetaSelectorRuntimeIdentity("beta", "v1", "timestamp", "app", "deployment|hash"),
        runMode = "CASUAL",
        strategyId = BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
        operation = BetaSelectorOperation.SET_ACTIVE_SCHEDULE_RULE_CASUAL,
        schedulePresetId = "preset-three",
        scheduleRuleIndex = 1,
        expectedScheduleStartTime = "00:00",
        expectedScheduleEndTime = "00:00",
        expectedScheduleRunMode = "WILD",
    )

    @Test
    fun `changes exactly the active identified row and preserves other persisted values`() {
        val unrelated = WorkTimeRuleSet("预设1", listOf(
            WorkTimeRule(WorkTime("08:00", "10:00"), emptySet(), RunModeEnum.STANDARD, "other", setOf(4), true),
        ), id = "preset-one")
        val input = listOf(unrelated, preset)

        val result = BetaScheduleRuleModeUpdate.apply(input, "preset-three", request)
        val mapper = jacksonObjectMapper()
        val persisted = mapper.readValue(
            mapper.writeValueAsString(result.ruleSets),
            Array<WorkTimeRuleSet>::class.java,
        ).toList()

        assertEquals(RunModeEnum.WILD, input[1].getTimeRules()[1].runMode, "copy-on-write leaves source untouched")
        assertEquals("preset-one", persisted[0].id)
        assertEquals("other", persisted[0].getTimeRules().single().strategyId)
        val rows = persisted[1].getTimeRules()
        assertEquals(listOf(RunModeEnum.WILD, RunModeEnum.CASUAL, RunModeEnum.STANDARD), rows.map { it.runMode })
        assertEquals(listOf("first", BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID, "third"), rows.map { it.strategyId })
        assertEquals(listOf(setOf(1), setOf(2), setOf(3)), rows.map { it.deckPos })
        assertEquals(listOf(true, true, false), rows.map { it.enable })
        assertEquals("00:00", rows[1].workTime.startTime)
        assertEquals("00:00", rows[1].workTime.endTime)
        assertEquals(result.readback.presetId, "preset-three")
        assertEquals(RunModeEnum.CASUAL.name, result.readback.runMode)
    }

    @Test
    fun `stale or ambiguous schedule identity fails closed`() {
        assertFailsWith<IllegalArgumentException> {
            BetaScheduleRuleModeUpdate.apply(listOf(preset), "another-preset", request)
        }
        assertFailsWith<IllegalArgumentException> {
            BetaScheduleRuleModeUpdate.apply(listOf(preset, preset.clone()), "preset-three", request)
        }
        assertFailsWith<IllegalArgumentException> {
            BetaScheduleRuleModeUpdate.apply(
                listOf(preset), "preset-three", request.copy(expectedScheduleRunMode = "STANDARD"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            BetaScheduleRuleModeUpdate.apply(
                listOf(preset), "preset-three", request.copy(expectedScheduleStartTime = "01:00"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            BetaScheduleRuleModeUpdate.apply(
                listOf(preset), "preset-three", request.copy(strategyId = "unexpected-strategy"),
            )
        }
        assertFailsWith<IllegalStateException> {
            BetaScheduleRuleModeUpdate.apply(
                listOf(preset), "preset-three", request.copy(scheduleRuleIndex = 9),
            )
        }
    }
}
