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
            selectedActionUi = "出牌：宝藏经销商",
            runnerUpActionUi = "出牌：幸运币",
            selectedReasonUi = "本回合计划收益最高",
            runnerUpReasonCode = "LOWER_GLOBAL_PLAN_COMPARATOR_RANK",
            selectedPlanNextAction = "打出(CAP_105:钩手拖曳)",
            selectedPlanNextActionUi = "出牌：钩手拖曳",
            runnerUpPlanNextAction = "打出(GVG_075:船载火炮)",
            filteredAlternativeCount = 2,
        )

        val line = explanation.toUiLine()
        assertTrue(line.contains("出牌：宝藏经销商 — 本回合计划收益最高"))
        assertTrue(line.contains("备选：出牌：幸运币 — 计划排序较低"))
        assertTrue(line.contains("后续动作：出牌：钩手拖曳"))
        assertFalse(line.contains("TOY_518"))
        assertFalse(line.contains("GLOBAL_TURN_PLAN"))
        assertFalse(line.contains("entity="))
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

        assertTrue(explanation.toUiLine().contains("备选：没有可验证的备选"))
        assertEquals(null, explanation.toRecord()["candidate2RunnerUpAction"])
        assertEquals("NO_SECOND_LEGAL_CANDIDATE", explanation.toRecord()["candidate2NotPlayedReasonCode"])
    }

    @Test
    fun `legacy pane text remains available for non-Beta channels`() {
        val explanation = MctsDecisionExplanation(
            decisionId = "decision-44",
            selectionMode = "GLOBAL_TURN_PLAN",
            selectedAction = "打出(TEST_001:测试牌)(cost=1,entity=4)",
            runnerUpAction = null,
            runnerUpReasonCode = "NO_SECOND_LEGAL_CANDIDATE",
            selectedPlanNextAction = null,
            runnerUpPlanNextAction = null,
            filteredAlternativeCount = 0,
        )
        assertTrue(explanation.toLegacyUiLine().contains("MCTS_DECISION_EXPLANATION MCTS决策[GLOBAL_TURN_PLAN]"))
        assertTrue(explanation.toLegacyUiLine().contains("#2候选=无第二个合法候选"))
    }
}
