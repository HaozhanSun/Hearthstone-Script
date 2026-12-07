package club.xiaojiawei.hsscriptcardsdk.mcts

/** Exact, deterministic evidence captured at the MCTS selection boundary. */
data class MctsDecisionExplanation(
    val decisionId: String,
    val selectionMode: String,
    val selectedAction: String?,
    val runnerUpAction: String?,
    val selectedActionUi: String? = null,
    val runnerUpActionUi: String? = null,
    val selectedReasonUi: String? = null,
    val selectedPlanNextActionUi: String? = null,
    val runnerUpReasonCode: String,
    val selectedPlanNextAction: String?,
    val runnerUpPlanNextAction: String?,
    val filteredAlternativeCount: Int,
    val selectedPolicyEvidence: Map<String, Any?> = emptyMap(),
    val runnerUpPolicyEvidence: Map<String, Any?> = emptyMap(),
    val selectedPlanPath: List<String> = emptyList(),
    val currentPlanAction: String? = null,
    val currentPlanActionIndex: Int? = null,
    val operatorWarnings: List<MctsOperatorWarning> = emptyList(),
) {
    fun toRecord(): Map<String, Any?> = linkedMapOf(
        "decisionId" to decisionId,
        "selectionMode" to selectionMode,
        "candidate1SelectedAction" to selectedAction,
        "candidate2RunnerUpAction" to runnerUpAction,
        "candidate2NotPlayedReasonCode" to runnerUpReasonCode,
        "selectedPlanNextAction" to selectedPlanNextAction,
        "runnerUpPlanNextAction" to runnerUpPlanNextAction,
        "filteredAlternativeCount" to filteredAlternativeCount,
        "selectedPolicyEvidence" to selectedPolicyEvidence,
        "runnerUpPolicyEvidence" to runnerUpPolicyEvidence,
        "selectedPlanPath" to selectedPlanPath,
        "currentPlanAction" to currentPlanAction,
        "currentPlanActionIndex" to currentPlanActionIndex,
        "operatorWarnings" to operatorWarnings.map(MctsOperatorWarning::toRecord),
        "reasonSource" to "MCTS_SELECTION_COMPARATOR",
        "llmUsed" to false,
    )

    fun toUiLine(): String = toUiLines().joinToString("\n")

    /** Preserve the pre-Beta-release display outside the requested Beta UI. */
    fun toLegacyUiLine(): String = buildString {
        append("MCTS_DECISION_EXPLANATION MCTS决策[${selectionMode}] #1选中=${selectedAction ?: "无可执行动作"}")
        append("；#2候选=${runnerUpAction ?: if (runnerUpReasonCode == "NO_SECOND_LEGAL_CANDIDATE") "无第二个合法候选" else "无可验证的第二候选"}")
        append("；未选原因=${legacyReasonText(runnerUpReasonCode)}")
        if (selectedPlanNextAction != null) append("；所选计划后续动作=$selectedPlanNextAction")
        if (runnerUpPlanNextAction != null) append("；次优计划后续动作=$runnerUpPlanNextAction")
        if (filteredAlternativeCount > 0) append("；另有${filteredAlternativeCount}个过滤项见决策日志")
    }

    /** UI-safe text uses only labels captured from the actual selected actions. */
    fun toUiLines(): List<String> = buildList {
        val selected = selectedActionUi ?: "本回合动作"
        add(if (selectedReasonUi.isNullOrBlank()) selected else "$selected — $selectedReasonUi")
        if (runnerUpActionUi != null) {
            add("备选：$runnerUpActionUi — ${reasonText(runnerUpReasonCode)}")
        } else {
            add("备选：没有可验证的备选")
        }
        selectedPlanNextActionUi?.let { add("后续动作：$it") }
    }

    private fun reasonText(code: String): String = when (code) {
        "LOWER_GLOBAL_PLAN_COMPARATOR_RANK" -> "计划排序较低"
        "LOWER_VISITS_VALUE_COMPARATOR_RANK" -> "搜索排序靠后"
        "LOWER_TERMINAL_PATH_COMPARATOR_RANK" -> "终局评分排序靠后"
        "LOWER_FALLBACK_COMPARATOR_RANK" -> "兜底比较排序靠后"
        else -> "没有可验证的未选原因"
    }

    private fun legacyReasonText(code: String): String = when (code) {
        "LOWER_GLOBAL_PLAN_COMPARATOR_RANK" -> "全局计划比较排序较低"
        "LOWER_VISITS_VALUE_COMPARATOR_RANK" -> "访问次数/价值比较排序较低"
        "LOWER_TERMINAL_PATH_COMPARATOR_RANK" -> "完整路径终局分比较排序较低或平分靠后"
        "LOWER_FALLBACK_COMPARATOR_RANK" -> "合法根动作兜底比较排序较低"
        "NO_SECOND_LEGAL_CANDIDATE" -> "没有第二个合法候选"
        "NO_RUNNER_UP_EVIDENCE" -> "搜索未提供可验证的第二候选"
        else -> "原因不可用($code)"
    }
}
