package club.xiaojiawei.hsscript.bean

import club.xiaojiawei.hsscript.utils.WorkTimeJitter
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkTimeRuleSetTest {

    @Test
    fun `copying a preset preserves its shared jitter setting`() {
        val original = WorkTimeRuleSet("预设1")
        original.jitterSeconds = 150

        val copy = original.clone()

        assertEquals(150, copy.jitterSeconds)
        copy.jitterSeconds = 30
        assertEquals(150, original.jitterSeconds)
    }

    @Test
    fun `jitter setting is bounded`() {
        val ruleSet = WorkTimeRuleSet("预设1")

        ruleSet.jitterSeconds = -5
        assertEquals(0, ruleSet.jitterSeconds)

        ruleSet.jitterSeconds = Int.MAX_VALUE
        assertEquals(WorkTimeJitter.MAX_JITTER_SECONDS, ruleSet.jitterSeconds)
    }

    @Test
    fun `jitter setting is persisted with a preset`() {
        val original = WorkTimeRuleSet("预设1")
        original.jitterSeconds = 150

        val json = jacksonObjectMapper().writeValueAsString(original)
        val restored = jacksonObjectMapper().readValue(json, WorkTimeRuleSet::class.java)

        assertTrue(json.contains("jitterSeconds"))
        assertEquals(150, restored.jitterSeconds)
    }

    @Test
    fun `cross-midnight work time survives preset save and load`() {
        val original = WorkTimeRuleSet(
            "跨午夜",
            listOf(
                WorkTimeRule(
                    WorkTime("23:43", "00:18"),
                    emptySet(),
                    RunModeEnum.STANDARD,
                    "",
                    emptySet(),
                    true,
                ),
            ),
        )

        val json = jacksonObjectMapper().writeValueAsString(original)
        val restored = jacksonObjectMapper().readValue(json, WorkTimeRuleSet::class.java)
        val restoredWorkTime = restored.getTimeRules().single().workTime

        assertTrue(json.contains("23:43"))
        assertTrue(json.contains("00:18"))
        assertEquals("23:43", restoredWorkTime.startTime)
        assertEquals("00:18", restoredWorkTime.endTime)
    }

    @Test
    fun `changing one scheduled row mode preserves other rows through preset persistence`() {
        val original = WorkTimeRuleSet(
            "预设3",
            listOf(
                WorkTimeRule(WorkTime("00:00", "06:00"), emptySet(), RunModeEnum.WILD, "wild-one", setOf(1), true),
                WorkTimeRule(WorkTime("06:00", "12:00"), emptySet(), RunModeEnum.WILD, "pirate-warrior", setOf(2), true),
                WorkTimeRule(WorkTime("12:00", "18:00"), emptySet(), RunModeEnum.STANDARD, "standard-three", setOf(3), false),
            ),
            id = "active-preset-three",
        )

        original.getTimeRules()[1].runMode = RunModeEnum.CASUAL

        val mapper = jacksonObjectMapper()
        val restored = mapper.readValue(mapper.writeValueAsString(original), WorkTimeRuleSet::class.java)
        val rows = restored.getTimeRules()

        assertEquals("active-preset-three", restored.id)
        assertEquals(listOf(RunModeEnum.WILD, RunModeEnum.CASUAL, RunModeEnum.STANDARD), rows.map { it.runMode })
        assertEquals(listOf("wild-one", "pirate-warrior", "standard-three"), rows.map { it.strategyId })
        assertEquals(listOf(setOf(1), setOf(2), setOf(3)), rows.map { it.deckPos })
        assertEquals(listOf(true, true, false), rows.map { it.enable })
        assertEquals(listOf("00:00", "06:00", "12:00"), rows.map { it.workTime.startTime })
    }

    @Test
    fun `invalid work time text remains invalid instead of becoming midnight`() {
        val workTime = WorkTime("not-a-time", "00:18")

        assertNull(workTime.parseStartTime())
        assertEquals("00:18", workTime.endTime)
        assertEquals("00:18", WorkTime.pattern.format(workTime.parseEndTime()))
    }
}
