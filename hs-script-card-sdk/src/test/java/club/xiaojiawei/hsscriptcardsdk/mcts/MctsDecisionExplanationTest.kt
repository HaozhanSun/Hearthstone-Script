package club.xiaojiawei.hsscriptcardsdk.mcts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MctsDecisionExplanationTest {
    @Test
    fun `global plan separates selected plan continuation from runner-up plan`() {
        val explanation = MctsDecisionExplanation(
            decisionId = "decision-42",
            selectionMode = "GLOBAL_TURN_PLAN",
            selectedAction = "打出(TOY_518:宝藏经销商)",
            runnerUpAction = "打出(COIN:幸运币)",
            runnerUpReasonCode = "LOWER_GLOBAL_PLAN_COMPARATOR_RANK",
            selectedPlanNextAction = "打出(CAP_105:钩手拖曳)",
            runnerUpPlanNextAction = "打出(GVG_075:船载火炮)",
            filteredAlternativeCount = 2,
        )

        val line = explanation.toUiLine()
        assertTrue(line.contains("#1选中=打出(TOY_518"))
        assertTrue(line.contains("#2候选=打出(COIN"))
        assertTrue(line.contains("全局计划比较排序较低"))
        assertTrue(line.contains("所选计划后续动作=打出(CAP_105"))
        assertTrue(line.contains("次优计划后续动作=打出(GVG_075"))
        assertTrue(line.contains("2个过滤项见决策日志"))
        assertFalse(explanation.toRecord()["llmUsed"] as Boolean)
        assertEquals("decision-42", explanation.toRecord()["decisionId"])
    }

    @Test
    fun `missing runner up is explicit and never fabricated`() {
        val explanation = MctsDecisionExplanation(
            decisionId = "decision-43",
            selectionMode = "VISITS_THEN_VALUE",
            selectedAction = "打出(TEST:测试牌)",
            runnerUpAction = null,
            runnerUpReasonCode = "NO_SECOND_LEGAL_CANDIDATE",
            selectedPlanNextAction = null,
            runnerUpPlanNextAction = null,
            filteredAlternativeCount = 0,
        )

        assertTrue(explanation.toUiLine().contains("#2候选=无第二个合法候选"))
        assertTrue(explanation.toUiLine().contains("没有第二个合法候选"))
        assertEquals(null, explanation.toRecord()["candidate2RunnerUpAction"])
        assertEquals("NO_SECOND_LEGAL_CANDIDATE", explanation.toRecord()["candidate2NotPlayedReasonCode"])
    }
}
