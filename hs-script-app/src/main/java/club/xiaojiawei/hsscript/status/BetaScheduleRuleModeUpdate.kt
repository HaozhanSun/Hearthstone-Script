package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.WorkTimeRuleSet
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum

/** Exact-match, copy-on-write update used only by the Beta selector command. */
internal object BetaScheduleRuleModeUpdate {
    data class Result(
        val ruleSets: List<WorkTimeRuleSet>,
        val readback: BetaSelectorScheduleRuleReadback,
    )

    fun apply(
        ruleSets: List<WorkTimeRuleSet>,
        activePresetId: String?,
        request: BetaSelectorRequest,
    ): Result {
        require(request.operation == BetaSelectorOperation.SET_ACTIVE_SCHEDULE_RULE_CASUAL) {
            "schedule-mode-operation-required"
        }
        require(request.runMode == BetaSelectorAllowlist.CASUAL_MODE) { "schedule-mode-must-be-casual" }
        require(activePresetId == request.schedulePresetId) { "schedule-preset-not-active" }

        val matchingPresetIndexes = ruleSets.indices.filter { ruleSets[it].id == request.schedulePresetId }
        require(matchingPresetIndexes.size == 1) { "schedule-preset-identity-not-unique" }
        val presetIndex = matchingPresetIndexes.single()
        val originalPreset = ruleSets[presetIndex]
        val originalRule = originalPreset.getTimeRules().getOrNull(request.scheduleRuleIndex)
            ?: error("schedule-rule-index-out-of-range")
        require(originalRule.runMode.name == request.expectedScheduleRunMode) { "schedule-rule-mode-changed" }
        require(originalRule.workTime.startTime == request.expectedScheduleStartTime &&
            originalRule.workTime.endTime == request.expectedScheduleEndTime) { "schedule-rule-time-changed" }
        require(originalRule.strategyId == request.strategyId) { "schedule-rule-strategy-changed" }
        require(originalRule.enable) { "schedule-rule-disabled" }

        val updatedRuleSets = ruleSets.map { it.clone() }
        val updatedPreset = updatedRuleSets[presetIndex]
        val updatedRules = updatedPreset.getTimeRules().map { it.clone() }.toMutableList()
        updatedRules[request.scheduleRuleIndex].runMode = RunModeEnum.CASUAL
        updatedPreset.setTimeRules(updatedRules)

        val updatedRule = updatedPreset.getTimeRules()[request.scheduleRuleIndex]
        return Result(
            updatedRuleSets,
            BetaSelectorScheduleRuleReadback(
                presetId = updatedPreset.id,
                ruleIndex = request.scheduleRuleIndex,
                runMode = updatedRule.runMode.name,
                startTime = updatedRule.workTime.startTime.orEmpty(),
                endTime = updatedRule.workTime.endTime.orEmpty(),
                strategyId = updatedRule.strategyId,
            ),
        )
    }
}
