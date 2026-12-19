package club.xiaojiawei.hsscript.utils

import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.util.DiagnosticLogChannelPolicy
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsOperatorWarning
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

    private val betaUserActionPrefixes = setOf(
        "SEASON_RANK_MONTHLY_REWARD_HUMAN_REQUIRED",
        "MATCHMAKING_WRONG_MODE_NOTICE",
        "STARTUP_STAGE_BLOCKED",
        "SCREEN_RECOVERY_UNKNOWN_RESTART_EXHAUSTED",
        "SCREEN_RECOVERY_RECONNECT_RESTART_EXHAUSTED",
        "USER_ACTION_REQUIRED",
        "OPERATOR_ACTION_REQUIRED",
        "MANUAL_INTERVENTION_REQUIRED",
        "LOGIN_REQUIRED",
        "PLATFORM_LOGIN_REQUIRED",
        "BATTLE_NET_LOGIN_REQUIRED",
        "AUTHENTICATION_REQUIRED",
        "CONFIGURATION_REQUIRED",
        "CONFIG_REQUIRED",
        "PLUGIN_LOAD_FAILED",
        "GAME_PATH_MISSING",
        "PLATFORM_PATH_MISSING",
    )

    fun isHiddenFromUi(message: String?): Boolean =
        message?.trim()?.let { raw -> hiddenUiPrefixes.any(raw::startsWith) } == true

    /** Noise-reduced entries shown to the operator must request a human action. */
    fun isBetaUserActionRequest(message: String?): Boolean {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return false
        if (betaUserActionPrefixes.any(raw::startsWith)) return true
        return raw.startsWith("插件加载失败") ||
            raw.startsWith("未配置卡组策略") ||
            raw.startsWith("需要配置炉石传说和战网路径") ||
            raw.startsWith("炉石传说路径为空") ||
            raw.startsWith("战网路径为空") ||
            raw.contains("程序路径读取失败，脚本无法正常运行") ||
            raw.contains("安装路径读取失败，脚本无法正常运行") ||
            raw.contains("程序路径无效") ||
            raw.contains("安装路径无效")
    }

    /** Deterministic MCTS explanations are concise operational output, not a request for user action. */
    fun isMctsDecisionExplanation(message: String?): Boolean =
        message?.trim()?.startsWith("MCTS_DECISION_EXPLANATION ") == true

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

    fun format(message: String?, releaseChannel: String = BuildInfo.RELEASE_CHANNEL): String {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return ""

        return when {
            raw.startsWith("MCTS_DECISION_EXPLANATION ") && DiagnosticLogChannelPolicy.betaNoiseReductionEnabled(releaseChannel) ->
                raw.removePrefix("MCTS_DECISION_EXPLANATION ").trim()
            raw.startsWith("SEASON_RANK_MONTHLY_REWARD_HUMAN_REQUIRED") ->
                "检测到赛季奖励页面，请手动关闭后恢复脚本。"
            raw.startsWith("MATCHMAKING_WRONG_MODE_NOTICE") ->
                "牌组模式与所选对战模式不匹配，请检查模式并重新选择牌组。"
            raw.startsWith("STARTUP_STAGE_BLOCKED") ||
                raw.startsWith("SCREEN_RECOVERY_UNKNOWN_RESTART_EXHAUSTED") ||
                raw.startsWith("SCREEN_RECOVERY_RECONNECT_RESTART_EXHAUSTED") ->
                "自动恢复未能继续，请检查炉石客户端后点击“开始”重试。"
            raw.startsWith("LOGIN_REQUIRED") ||
                raw.startsWith("PLATFORM_LOGIN_REQUIRED") ||
                raw.startsWith("BATTLE_NET_LOGIN_REQUIRED") ||
                raw.startsWith("AUTHENTICATION_REQUIRED") ->
                "请登录战网后再继续。"
            raw.startsWith("CONFIGURATION_REQUIRED") ||
                raw.startsWith("CONFIG_REQUIRED") ||
                raw.startsWith("GAME_PATH_MISSING") ||
                raw.startsWith("PLATFORM_PATH_MISSING") ||
                raw.startsWith("需要配置炉石传说和战网路径") ||
                raw.startsWith("炉石传说路径为空") ||
                raw.startsWith("战网路径为空") ->
                "请在设置中填写炉石与战网路径。"
            raw.startsWith("PLUGIN_LOAD_FAILED") || raw.startsWith("插件加载失败") ->
                "插件加载失败，请检查插件设置或禁用故障插件后重试。"
            raw.startsWith("未配置卡组策略") ->
                "尚未配置卡组策略，请在设置中选择策略后再开始。"
            raw.contains("程序路径读取失败，脚本无法正常运行") ||
                raw.contains("安装路径读取失败，脚本无法正常运行") ||
                raw.contains("程序路径无效") || raw.contains("安装路径无效") ->
                "安装路径无效，请在设置中检查炉石与战网路径。"
            raw.startsWith("USER_ACTION_REQUIRED") ||
                raw.startsWith("OPERATOR_ACTION_REQUIRED") ||
                raw.startsWith("MANUAL_INTERVENTION_REQUIRED") ->
                value(raw, "message")?.takeIf { it.isNotBlank() }
                    ?: "需要手动处理，请查看应用通知中的操作提示。"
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
            raw.startsWith("MCTS_OPERATOR_WARNING ") -> formatMctsOperatorWarning(raw)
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

    private fun formatMctsOperatorWarning(raw: String): String {
        val name = raw.substringAfter(" name=", "").substringBefore(" kind=").trim()
            .takeIf { it.isNotBlank() && !it.startsWith("UNKNOWN", ignoreCase = true) }
        val reasons = value(raw, "reason").orEmpty().split(',').filter(String::isNotBlank)
        val kind = value(raw, "kind")
        val identityIncomplete = kind == "IDENTITY" || kind == "IDENTITY_FILTERED"
        val prefix = name?.let { "$it：" }.orEmpty()
        val condition = when {
            reasons.any { it == "aredar-brute-not-last-card-in-hand" } -> "当前策略暂缓这张牌"
            reasons.any { it.startsWith("aredar-brute-") } -> "卡牌专属条件未满足"
            reasons.isNotEmpty() -> "当前策略暂缓这张牌"
            else -> null
        }
        return when {
            identityIncomplete -> MctsOperatorWarning.identityUiLine(
                name, value(raw, "cardId"), value(raw, "entityId"),
            )
            condition != null -> "${prefix}暂未出牌：$condition。"
            else -> "卡牌动作暂缓，请查看脚本日志。"
        }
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
