package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.WorkTime
import club.xiaojiawei.hsscript.bean.WorkTimeRule
import club.xiaojiawei.hsscript.bean.WorkTimeRuleSet
import club.xiaojiawei.hsscript.enums.DEFAULT_OPERATIONS
import club.xiaojiawei.hsscript.enums.OperateEnum
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum

/**
 * Pure model-clone transformations for bridge time preset/rule CRUD.
 *
 * Every operation clones the whole preset list first and mutates only the
 * clones, so a rejected or half-applied change can never corrupt the live
 * model; the watcher persists a successful result through
 * [WorkTimeStatus.storeWorkTimeSchedule].
 *
 * The bridge never reads, returns, or sets rule `operates`. Fresh and
 * copied rules are sanitized to the harmless close-game/close-platform
 * subset; updating an existing rule preserves whatever operates the user
 * configured in the UI, untouched and unexposed. Shutdown, sleep, lock
 * and screen-off operations therefore cannot be created through the
 * bridge.
 */
object BetaControlTimeModel {
    const val MAX_PRESETS = 32
    const val MAX_RULES_PER_PRESET = 32
    const val MAX_NAME_LENGTH = 64
    const val MAX_JITTER_SECONDS = 86_400
    const val WEEKDAY_COUNT = 7

    private val SAFE_OPERATES = setOf(OperateEnum.CLOSE_GAME, OperateEnum.CLOSE_PLATFORM)

    data class Result(
        val presets: List<WorkTimeRuleSet>,
        val weekdayPresetIds: List<String>,
        val presetId: String = "",
        val ruleIndex: Int? = null,
    )

    fun validPresetName(name: String): Boolean {
        val trimmed = name.trim()
        return trimmed.isNotEmpty() && trimmed.length <= MAX_NAME_LENGTH &&
            trimmed.none { it.isISOControl() || it == '|' }
    }

    /** Parses "1,3,9" into a deck-position set; null means malformed. */
    fun parseDeckPos(value: String): Set<Int>? {
        if (value.isBlank()) return emptySet()
        val parts = value.split(',').map { it.trim() }
        if (parts.any { it.isEmpty() }) return null
        val parsed = parts.map { it.toIntOrNull() ?: return null }
        if (parsed.any { it !in 1..9 } || parsed.distinct().size != parsed.size) return null
        return parsed.toSet()
    }

    fun sanitizedOperates(operates: Set<OperateEnum>): Set<OperateEnum> =
        operates.intersect(SAFE_OPERATES).ifEmpty { DEFAULT_OPERATIONS.toSet() }

    private fun clonePresets(presets: List<WorkTimeRuleSet>): MutableList<WorkTimeRuleSet> =
        presets.map { it.clone() }.toMutableList()

    private fun normalizeWeekday(weekdayPresetIds: List<String>): List<String> =
        List(WEEKDAY_COUNT) { index -> weekdayPresetIds.getOrNull(index).orEmpty() }

    private fun mutablePreset(
        presets: List<WorkTimeRuleSet>,
        presetId: String,
    ): WorkTimeRuleSet? {
        if (presetId.isEmpty()) return null
        return presets.singleOrNull { it.id == presetId }
    }

    fun createPreset(
        presets: List<WorkTimeRuleSet>,
        weekdayPresetIds: List<String>,
        name: String,
        copyFromPresetId: String,
        jitterSeconds: Int?,
    ): Result? {
        if (!validPresetName(name) || presets.size >= MAX_PRESETS) return null
        if (jitterSeconds != null && jitterSeconds !in 0..MAX_JITTER_SECONDS) return null
        val cloned = clonePresets(presets)
        val created = if (copyFromPresetId.isEmpty()) {
            WorkTimeRuleSet(name.trim(), emptyList())
        } else {
            val source = cloned.singleOrNull { it.id == copyFromPresetId } ?: return null
            source.clone().also { copy ->
                copy.reGenerateId()
                copy.setName(name.trim())
                copy.setTimeRules(
                    copy.getTimeRules().map { rule ->
                        rule.clone().also { it.operates = sanitizedOperates(it.operates) }
                    },
                )
            }
        }
        if (jitterSeconds != null) created.jitterSeconds = jitterSeconds
        cloned.add(created)
        return Result(cloned, normalizeWeekday(weekdayPresetIds), presetId = created.id)
    }

    fun updatePreset(
        presets: List<WorkTimeRuleSet>,
        weekdayPresetIds: List<String>,
        presetId: String,
        name: String,
        jitterSeconds: Int?,
    ): Result? {
        if (name.isNotEmpty() && !validPresetName(name)) return null
        if (jitterSeconds != null && jitterSeconds !in 0..MAX_JITTER_SECONDS) return null
        if (name.isEmpty() && jitterSeconds == null) return null
        val cloned = clonePresets(presets)
        val preset = mutablePreset(cloned, presetId) ?: return null
        if (name.isNotEmpty()) preset.setName(name.trim())
        if (jitterSeconds != null) preset.jitterSeconds = jitterSeconds
        return Result(cloned, normalizeWeekday(weekdayPresetIds), presetId = preset.id)
    }

    fun deletePreset(
        presets: List<WorkTimeRuleSet>,
        weekdayPresetIds: List<String>,
        presetId: String,
        clearWeekdays: Boolean = false,
    ): Result? {
        val weekday = normalizeWeekday(weekdayPresetIds)
        // Refuse to strand a weekday mapping on a deleted preset unless
        // the caller explicitly clears those weekdays in the same clone.
        if (presetId.isEmpty() || (presetId in weekday && !clearWeekdays)) return null
        val cloned = clonePresets(presets)
        val preset = mutablePreset(cloned, presetId) ?: return null
        cloned.remove(preset)
        val cleared = weekday.map { if (it == presetId) "" else it }
        return Result(cloned, cleared, presetId = presetId)
    }

    fun createRule(
        presets: List<WorkTimeRuleSet>,
        weekdayPresetIds: List<String>,
        presetId: String,
        startTime: String,
        endTime: String,
        runMode: RunModeEnum,
        strategyId: String,
        deckPos: Set<Int>,
        enabled: Boolean,
    ): Result? {
        val cloned = clonePresets(presets)
        val preset = mutablePreset(cloned, presetId) ?: return null
        if (preset.getTimeRules().size >= MAX_RULES_PER_PRESET) return null
        val rule = WorkTimeRule(
            WorkTime(startTime, endTime),
            DEFAULT_OPERATIONS.toSet(),
            runMode,
            strategyId,
            deckPos.ifEmpty { setOf(1) },
            enabled,
        )
        preset.setTimeRules(preset.getTimeRules() + rule)
        return Result(
            cloned,
            normalizeWeekday(weekdayPresetIds),
            presetId = preset.id,
            ruleIndex = preset.getTimeRules().lastIndex,
        )
    }

    fun updateRule(
        presets: List<WorkTimeRuleSet>,
        weekdayPresetIds: List<String>,
        presetId: String,
        ruleIndex: Int,
        startTime: String,
        endTime: String,
        runMode: RunModeEnum,
        strategyId: String,
        /** Null keeps the existing deck positions. */
        deckPos: Set<Int>?,
        enabled: Boolean,
    ): Result? {
        val cloned = clonePresets(presets)
        val preset = mutablePreset(cloned, presetId) ?: return null
        val existing = preset.getTimeRules().getOrNull(ruleIndex) ?: return null
        // Preserve operates and paired strategies exactly as configured in
        // the UI; the bridge neither reads nor writes them.
        val replacement = existing.clone().also { rule ->
            rule.workTime = WorkTime(startTime, endTime)
            rule.runMode = runMode
            rule.strategyId = strategyId
            if (deckPos != null) rule.deckPos = deckPos
            rule.enable = enabled
        }
        preset.setTimeRules(
            preset.getTimeRules().mapIndexed { index, rule ->
                if (index == ruleIndex) replacement else rule
            },
        )
        return Result(cloned, normalizeWeekday(weekdayPresetIds), presetId, ruleIndex)
    }

    fun deleteRule(
        presets: List<WorkTimeRuleSet>,
        weekdayPresetIds: List<String>,
        presetId: String,
        ruleIndex: Int,
    ): Result? {
        val cloned = clonePresets(presets)
        val preset = mutablePreset(cloned, presetId) ?: return null
        if (ruleIndex !in preset.getTimeRules().indices) return null
        preset.setTimeRules(
            preset.getTimeRules().filterIndexed { index, _ -> index != ruleIndex },
        )
        return Result(cloned, normalizeWeekday(weekdayPresetIds), presetId, ruleIndex)
    }

    fun copyRule(
        presets: List<WorkTimeRuleSet>,
        weekdayPresetIds: List<String>,
        presetId: String,
        ruleIndex: Int,
    ): Result? {
        val cloned = clonePresets(presets)
        val preset = mutablePreset(cloned, presetId) ?: return null
        if (preset.getTimeRules().size >= MAX_RULES_PER_PRESET) return null
        val source = preset.getTimeRules().getOrNull(ruleIndex) ?: return null
        val copy = source.clone().also { it.operates = sanitizedOperates(it.operates) }
        preset.setTimeRules(preset.getTimeRules() + copy)
        return Result(
            cloned,
            normalizeWeekday(weekdayPresetIds),
            presetId,
            preset.getTimeRules().lastIndex,
        )
    }

    /** [dayIndex] is 0=Monday .. 6=Sunday; blank [presetId] clears the day. */
    fun setWeekdayPreset(
        presets: List<WorkTimeRuleSet>,
        weekdayPresetIds: List<String>,
        dayIndex: Int,
        presetId: String,
    ): Result? {
        if (dayIndex !in 0 until WEEKDAY_COUNT) return null
        if (presetId.isNotEmpty() && presets.none { it.id == presetId }) return null
        val weekday = normalizeWeekday(weekdayPresetIds).toMutableList()
        weekday[dayIndex] = presetId
        return Result(clonePresets(presets), weekday, presetId = presetId, ruleIndex = dayIndex)
    }
}
