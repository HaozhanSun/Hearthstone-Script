package club.xiaojiawei.hsscript.utils

import java.io.File
import java.net.URI
import java.nio.file.Paths

/**
 * Converts the operational log feed into short messages suitable for the
 * small, always-visible application window. The file appenders still receive
 * the original message, so this class deliberately only changes presentation.
 */
object UiLogFormatter {

    private val whitespace = Regex("\\s+")
    private val keyValue = Regex("(?:^|\\s)([A-Za-z][A-Za-z0-9_]*)=([^\\s]+)")
    private val fileTargetPattern = Regex(
        "(?:^|\\s)(?:screenshotLink|unknownStateScreenshotLink|path|link)=" +
            "((?:file:/|[A-Za-z]:[\\\\/]|\\\\\\\\).+?)(?=\\s+[A-Za-z][A-Za-z0-9_]*=|$)"
    )

    /**
     * Machine-readable post-mortem diagnostics that belong in hs_script.log,
     * not in the compact operational feed shown in the main window.
     */
    private val hiddenUiPrefixes = setOf(
        "PERSISTENT_STREAK_GUARD_",
        // These are machine-readable E2E safety diagnostics. Keep them in
        // the file/console evidence, but do not flood the compact user feed.
        "E2E_NATIVE_SKIP",
        "E2E_SAFE_TERMINATE",
        // The ROI line repeats the same evidence path already shown by
        // RANK_OCR_EVIDENCE. Keep it in the file log, not the compact UI.
        "RANK_OCR_ROI",
        // Each PaddleX rank read can emit one diagnostic line per probe
        // (bigRoi/smallRoi). The aggregate RANK_OCR line already presents
        // the selected result; showing probe lines here makes a resolved
        // rank appear to regress to "待确认" in the compact UI.
        "RANK_OCR_PROBE",
        // Waiting is an internal retry/state signal, not a user-facing
        // decision. It can be emitted once per Power.log batch while the
        // mulligan boundary is not ready.
        "RANK_POLICY_WAITING_",
        "RANK_POLICY_SKIP",
    )

    private val betaRoutineUiPrefixes = setOf(
        "LIFECYCLE_HEARTBEAT",
        "E2E_WINDOW_RECT",
        "MCTS_DEBUG_RANKING",
        "MCTS_DEBUG_CANDIDATE",
        "MCTS_DEBUG_BEST_PATH",
        "MCTS_DEBUG_GLOBAL_PLAN",
        // The startup-failure monitor owns this deferred recovery; repeated
        // handoff diagnostics add no operator action and remain in the file log.
        "NO_PROGRESS_RECOVERY_DELEGATED",
    )

    fun isHiddenFromUi(message: String?): Boolean =
        message?.trim()?.let { raw -> hiddenUiPrefixes.any(raw::startsWith) } == true

    /** Beta-only routine diagnostics stay in the file/debug trace, not the operator feed. */
    fun isBetaRoutineNoiseFromUi(message: String?): Boolean {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return false
        if (betaRoutineUiPrefixes.any(raw::startsWith)) return true
        if (raw.startsWith("BETA_CANDIDATE_SCREEN_OBSERVATION") && raw.contains("reason=manual-pause")) return true
        if (raw.startsWith("SURRENDER_POLICY_BYPASS") && raw.contains("reason=never-surrender")) return true
        // This is the expected wait while startup recovery owns an unbound
        // Power.log. Keep non-wait recovery decisions visible to operators.
        if (raw.startsWith("NO_PROGRESS_OBSERVED") &&
            raw.contains("action=WAIT_EXPECTED") &&
            raw.contains("reason=process-missing-unbound-log-grace")
        ) return true
        return false
    }

    /**
     * Returns the local file represented by a screenshot diagnostic, if one
     * is present. The compact UI deliberately hides absolute paths, but the
     * side panel still needs the target to create a real clickable control.
     */
    fun fileTarget(message: String?): String? {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val target = fileTargetPattern.find(raw)?.groupValues?.getOrNull(1)?.trim() ?: return null
        return runCatching {
            if (target.startsWith("file:", ignoreCase = true)) {
                Paths.get(URI(target)).toFile().absolutePath
            } else {
                File(target).absolutePath
            }
        }.getOrNull()
    }

    fun format(message: String?): String {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return ""

        return when {
            raw.startsWith("MULLIGAN_SCREENSHOT_FAILED") ->
                "换牌截图保存失败 · ${gameAndStage(raw)}"
            raw.startsWith("MULLIGAN_SCREENSHOT") ->
                "换牌截图已保存 · ${gameAndStage(raw)}"
            raw.startsWith("GAME_RESULT_SCREENSHOT_FAILED") ->
                "结算截图保存失败 · ${totalGameNumber(raw)}"
            raw.startsWith("GAME_RESULT_SCREENSHOT") ->
                "结算截图已保存 · ${gameAndOutcome(raw)}"
            raw.startsWith("RANK_OCR_EVIDENCE") ->
                "等级截图已保存 · 识别结果待确认"
            raw.startsWith("RANK_OCR") -> formatRankOcr(raw)
            raw.startsWith("RANK_POLICY") -> formatRankPolicy(raw)
            raw.startsWith("SURRENDER_POLICY_TRIGGERED") -> formatSurrenderTrigger(raw)
            raw.startsWith("SURRENDER_ACTION_REQUESTED") -> formatSurrenderAction(raw, requested = true)
            raw.startsWith("SURRENDER_ACTION_BLOCKED") -> formatSurrenderAction(raw, requested = false)
            raw.startsWith("MCTS_NEW_DECK_CARD") -> formatDeckCardSummary(raw)
            raw.startsWith("SCREEN_RECOVERY") -> formatRecovery(raw)
            raw.startsWith("UNKNOWN_STATE_SCREENSHOT") -> "未知画面截图已保存"
            raw.startsWith("DEBUG_SCREENSHOT") -> "调试截图已保存"
            raw.startsWith("E2E_WINDOW_DISCOVERY") -> formatE2EWindowDiscovery(raw)
            raw.startsWith("CARD_ACTION_UNRECOGNIZED") -> formatUnrecognizedCard(raw)
            raw.startsWith("E2E_") -> "端到端诊断 · ${raw.substringBefore(' ')}"
            else -> simplify(raw)
        }
    }

    private fun formatRankOcr(raw: String): String {
        val tier = tierLabel(value(raw, "tier"))
        val rank = value(raw, "rank")?.takeUnless { it.isUnknownValue() }
        val text = value(raw, "text")?.takeUnless { it.isUnknownValue() }
        val recognized = when {
            tier != null && rank != null -> "$tier${rank}级"
            tier != null -> "$tier · 等级待确认"
            else -> "段位等级待确认"
        }
        return listOfNotNull(
            "等级识别",
            text?.let { "OCR=$it" },
            recognized,
        ).joinToString(" · ")
    }

    private fun formatRankPolicy(raw: String): String {
        val rank = value(raw, "rank")
        val tier = tierLabel(value(raw, "tier"))
        val decision = when {
            raw.contains("TRIGGER", ignoreCase = true) -> "触发投降"
            raw.contains("CONTINUE", ignoreCase = true) -> "继续运行"
            else -> "已评估"
        }
        val level = if (tier != null && rank != null) " · $tier${rank}级" else ""
        val reason = value(raw, "reason")?.takeUnless { it.isUnknownValue() }
        return listOfNotNull("等级策略$level · $decision", reason).joinToString(" · ")
    }

    private fun formatSurrenderTrigger(raw: String): String {
        val stage = value(raw, "stage")
        val rank = value(raw, "rank")?.takeUnless { it.isUnknownValue() }
        val tier = tierLabel(value(raw, "tier"))
        val reason = value(raw, "reason")?.takeUnless { it.isUnknownValue() }
        val context = listOfNotNull(
            tier,
            rank?.let { "${it}级" },
            stage?.takeUnless { it.isUnknownValue() },
        ).joinToString(" ")
        return listOfNotNull(
            if (stage == "CURRENT_RANK_RESOLVED") "等级策略 · 触发投降" else "投降策略 · 触发投降",
            context.takeIf { it.isNotBlank() },
            reason,
        ).joinToString(" · ")
    }

    private fun formatSurrenderAction(raw: String, requested: Boolean): String {
        val source = value(raw, "source")
        val rule = value(raw, "rule")
        val reason = value(raw, "reason")?.takeUnless { it.isUnknownValue() }
            ?: value(raw, "requestedReason")?.takeUnless { it.isUnknownValue() }
        return listOfNotNull(
            if (requested) "投降动作已请求" else "投降动作已阻止",
            source?.let { "来源=$it" },
            rule?.let { "规则=$it" },
            reason,
        ).joinToString(" · ")
    }

    private fun formatDeckCardSummary(raw: String): String {
        val count = value(raw, "count")
        val tuning = value(raw, "manualTuning")
        val tuningText = when (tuning?.uppercase()) {
            "UNSET" -> "手动调优未设置"
            "SET" -> "已启用手动调优"
            else -> null
        }
        return listOfNotNull("MCTS · 新牌组已识别${count?.let { " · ${it}张牌" }}", tuningText).joinToString(" · ")
    }

    private fun formatRecovery(raw: String): String {
        val state = value(raw, "state")
        return if (state.isNullOrBlank()) "屏幕恢复 · 已触发" else "屏幕恢复 · 当前状态 $state"
    }

    private fun formatE2EWindowDiscovery(raw: String): String = when (value(raw, "state")) {
        "FOUND" -> listOfNotNull("端到端 · 已发现游戏窗口", value(raw, "pid")?.let { "PID=$it" })
            .joinToString(" · ")
        "FALLBACK_COORDINATES" -> "端到端 · 未发现游戏窗口，已改用安全坐标输入"
        "MISSING" -> "端到端 · 未发现游戏窗口"
        else -> "端到端诊断 · E2E_WINDOW_DISCOVERY"
    }

    private fun formatUnrecognizedCard(raw: String): String = listOfNotNull(
        "未识别卡牌",
        value(raw, "cardName"),
        value(raw, "cardId")?.let { "ID=$it" },
        value(raw, "reason")?.let { "原因=$it" },
    ).joinToString(" · ")

    private fun gameAndStage(raw: String): String {
        val game = gameNumber(raw)
        val stage = when (value(raw, "stage")) {
            "pre-confirm" -> "确认前"
            "post-confirm" -> "确认后"
            else -> value(raw, "stage")
        }
        return listOfNotNull(game.takeIf { it.isNotBlank() }, stage).joinToString(" · ")
    }

    private fun gameAndOutcome(raw: String): String {
        val game = totalGameNumber(raw)
        val outcome = value(raw, "outcome")
        return listOfNotNull(game.takeIf { it.isNotBlank() }, outcome).joinToString(" · ")
    }

    private fun gameNumber(raw: String): String = value(raw, "game")?.let { "第${it}局" }.orEmpty()

    private fun totalGameNumber(raw: String): String = value(raw, "game")?.let { "总第${it}局" }.orEmpty()

    private fun tierLabel(value: String?): String? = when (value?.uppercase()) {
        "BRONZE" -> "青铜"
        "SILVER" -> "白银"
        "GOLD" -> "黄金"
        "PLATINUM" -> "白金"
        "DIAMOND" -> "钻石"
        "LEGEND" -> "传说"
        "UNKNOWN", "<BLANK>", "<EMPTY>" -> null
        else -> value
    }

    private fun value(raw: String, name: String): String? =
        keyValue.findAll(raw).firstOrNull { it.groupValues[1] == name }?.groupValues?.get(2)

    private fun String.isUnknownValue(): Boolean =
        isBlank() || equals("UNKNOWN", ignoreCase = true) ||
            equals("<BLANK>", ignoreCase = true) || equals("<EMPTY>", ignoreCase = true)

    private fun simplify(raw: String): String {
        var result = raw
            .replace(Regex("\\s+(?:path|screenshotLink|link)=.+$"), " · 详细路径见脚本日志")
            .replace(Regex("\\s+regions=\\S+"), "")
            .replace(Regex("\\s+cards=\\S+"), "")
            .replace(whitespace, " ")
            .trim()

        // Keep ordinary Chinese messages untouched, but make the remaining
        // diagnostic key/value feed less cryptic when it is shown in the UI.
        if (result.contains('=') && result.length < 180) {
            result = result.replace(Regex("\\b([A-Za-z][A-Za-z0-9_]*)="), "$1：")
        }
        return result
    }
}
