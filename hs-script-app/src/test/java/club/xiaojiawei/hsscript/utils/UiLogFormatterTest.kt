package club.xiaojiawei.hsscript.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ch.qos.logback.classic.Level
import club.xiaojiawei.hsscript.appender.ExtraLogAppender

class UiLogFormatterTest {

    @Test
    fun `screenshot messages show the useful context instead of an absolute path`() {
        val message = UiLogFormatter.format(
            "MULLIGAN_SCREENSHOT stage=post-confirm game=17 " +
                "path=C:\\Users\\yzjsh\\Documents\\Codex\\Hearthstone Script\\log\\mulligan\\game-0017.png"
        )

        assertEquals("换牌截图已保存 · 第17局 · 确认后", message)
        assertFalse(message.contains("C:\\"))
    }

    @Test
    fun `result screenshot messages identify the all matches ordinal`() {
        val message = UiLogFormatter.format(
            "GAME_RESULT_SCREENSHOT outcome=win game=133 scope=all-matches " +
                "path=C:\\Users\\test\\game-0133-win.png",
        )

        assertEquals("结算截图已保存 · 总第133局 · win", message)
        assertFalse(message.contains("scope="))
    }

    @Test
    fun `screenshot diagnostics expose a clickable Windows file target`() {
        val target = UiLogFormatter.fileTarget(
            "DEBUG_SCREENSHOT event=screen-recovery " +
                "path=C:\\Users\\test user\\screenshots\\recovery.png " +
                "link=file:/C:/Users/test%20user/screenshots/recovery.png"
        )

        assertEquals("C:\\Users\\test user\\screenshots\\recovery.png", target)
    }

    @Test
    fun `screenshot diagnostics accept file URI when only link is present`() {
        val target = UiLogFormatter.fileTarget(
            "RANK_OCR_EVIDENCE link=file:/C:/Users/test%20user/screenshots/rank.png"
        )

        assertEquals("C:\\Users\\test user\\screenshots\\rank.png", target)
    }

    @Test
    fun `rank messages retain the readable result but hide OCR candidate noise`() {
        val message = UiLogFormatter.format(
            "RANK_OCR text=8 candidates=939|51|191|91 visualTenHint=true tier=SILVER rank=10"
        )

        assertEquals("等级识别 · OCR=8 · 白银10级", message)
        assertFalse(message.contains("candidates"))
        assertFalse(message.contains("visualTenHint"))
    }

    @Test
    fun `uncertain rank keeps only the short OCR and tier summary`() {
        val message = UiLogFormatter.format(
            "RANK_OCR text=1 candidates=1|1|39 visualTenHint=true tier=SILVER rank=UNKNOWN"
        )

        assertEquals("等级识别 · OCR=1 · 白银 · 等级待确认", message)
        assertFalse(message.contains("candidates"))
        assertFalse(message.contains("visualTenHint"))
    }

    @Test
    fun `long MCTS card diagnostics become a short operational summary`() {
        val message = UiLogFormatter.format(
            "MCTS_NEW_DECK_CARD count=16 manualTuning=UNSET priorityStatus=UNSET " +
                "playStyleStatus=UNSET cards=VAC_929,VAC_938,VAC_926t"
        )

        assertEquals("MCTS · 新牌组已识别 · 16张牌 · 手动调优未设置", message)
        assertFalse(message.contains("VAC_929"))
    }

    @Test
    fun `Beta MCTS identity warnings retain card identity without decision identifiers`() {
        val identity = UiLogFormatter.format(
            "MCTS_OPERATOR_WARNING name=艾瑞达蛮兵 kind=IDENTITY_FILTERED " +
                "reason=ID_ONLY,UNKNOWN_ENTITY_NAME,INVALID_CARD_TYPE,MISSING_CARD_ID " +
                "cardId=VAC_938 entityId=entity-123 decisionId=decision-456",
        )
        assertEquals("识别信息不完整：艾瑞达蛮兵 (VAC_938)。", identity)
        assertFalse(identity.contains("MCTS_OPERATOR_WARNING"))
        assertTrue(identity.contains("VAC_938"))
        assertFalse(identity.contains("entity-123"))
        assertFalse(identity.contains("decision-456"))
        assertFalse(identity.contains("ID_ONLY"))
        assertFalse(identity.contains("UNKNOWN_ENTITY_NAME"))
        assertFalse(identity.contains("INVALID_CARD_TYPE"))
        assertFalse(identity.contains("MISSING_CARD_ID"))

        val filtered = UiLogFormatter.format(
            "MCTS_OPERATOR_WARNING name=艾瑞达蛮兵 kind=FILTERED_PLAY " +
                "reason=aredar-brute-not-last-card-in-hand cardId=GDB_320 entityId=entity-7",
        )
        assertEquals("艾瑞达蛮兵：暂未出牌：当前策略暂缓这张牌。", filtered)
        assertFalse(filtered.contains("aredar-brute"))
        assertTrue(ExtraLogAppender().shouldShowInUi(
            "MCTS_OPERATOR_WARNING name=艾瑞达蛮兵 kind=FILTERED_PLAY reason=aredar-brute-not-last-card-in-hand",
            Level.INFO_INT,
            betaNoiseReduction = true,
        ))
        assertFalse(ExtraLogAppender().shouldShowInUi(
            "MCTS_OPERATOR_WARNING name=艾瑞达蛮兵 kind=FILTERED_PLAY reason=aredar-brute-not-last-card-in-hand",
            Level.INFO_INT,
            betaNoiseReduction = false,
        ))
    }

    @Test
    fun `identity warnings show actual observed cards and distinguish missing names`() {
        val examples = listOf(
            "前锋战斧" to "BAR_844",
            "南海船长" to "CORE_NEW1_027",
            "尤格-萨隆的谜之匣" to "ULD_216",
            "Mass Polymorph" to "AV_218",
            "群体变形" to "AV_218",
            "列王遗宝" to "TLC_334",
            "深呼吸" to "ONY_006",
            "开进码头" to "SW_028",
            "狂暴邪翼蝠" to "YOD_032",
        )
        for ((name, id) in examples) {
            assertEquals(
                "识别信息不完整：$name ($id)。",
                UiLogFormatter.format("MCTS_OPERATOR_WARNING name=$name kind=IDENTITY_FILTERED reason=ID_ONLY cardId=$id entityId=123"),
            )
        }
        assertEquals(
            "识别信息不完整：名称未确认 (BE_042)。",
            UiLogFormatter.format("MCTS_OPERATOR_WARNING name=未识别卡牌 kind=IDENTITY_FILTERED reason=ID_ONLY cardId=BE_042 entityId=195"),
        )
        assertEquals(
            "识别信息不完整：名称未确认 (AV_218)。",
            UiLogFormatter.format("MCTS_OPERATOR_WARNING name=UNKNOWN ENTITY kind=IDENTITY reason=UNKNOWN_ENTITY_NAME cardId=AV_218 entityId=188"),
        )
        assertEquals(
            "识别信息不完整：名称及卡牌ID未确认 (实体 195)。",
            UiLogFormatter.format("MCTS_OPERATOR_WARNING name=UNKNOWN ENTITY kind=IDENTITY_FILTERED reason=MISSING_CARD_ID cardId= entityId=195"),
        )
        assertEquals(
            "识别信息不完整：名称及卡牌ID未确认（无可用实体ID）。",
            UiLogFormatter.format("MCTS_OPERATOR_WARNING name=未识别卡牌 kind=IDENTITY reason=MISSING_CARD_ID cardId= entityId="),
        )
    }

    @Test
    fun `ordinary Chinese messages remain readable`() {
        val message = UiLogFormatter.format("当前处于：特殊效果触发阶段")

        assertTrue(message.contains("特殊效果触发阶段"))
        assertFalse(message.contains("="))
    }

    @Test
    fun `persistent streak evidence stays in the file log only`() {
        val message =
            "PERSISTENT_STREAK_GUARD_RECOVERY_CONTINUE strategy=pirate rule=MAX_CONSECUTIVE_WINS " +
                "consecutiveWins=5 action=CONTINUE evidence=id=17:result=WIN:surrendered=false"

        assertTrue(UiLogFormatter.isHiddenFromUi(message))
        assertFalse(UiLogFormatter.isHiddenFromUi("当前处于：回合结束阶段"))
    }

    @Test
    fun `native E2E skip diagnostics stay out of the user feed`() {
        val messages = listOf(
            "E2E_NATIVE_SKIP CreateMutex",
            "E2E_NATIVE_SKIP UpdateGameWindow polling",
            "E2E_NATIVE_SKIP system proxy lookup enabled=false",
        )

        assertTrue(messages.all(UiLogFormatter::isHiddenFromUi))
        assertTrue(messages.map(UiLogFormatter::format).all { it.startsWith("端到端诊断") })
    }

    @Test
    fun `window discovery has a short user-facing state message`() {
        assertEquals(
            "端到端 · 已发现游戏窗口 · PID=33552",
            UiLogFormatter.format(
                "E2E_WINDOW_DISCOVERY state=FOUND handle=native@0x47e0888 pid=33552 process=Hearthstone.exe"
            ),
        )
        assertEquals(
            "端到端 · 未发现游戏窗口",
            UiLogFormatter.format("E2E_WINDOW_DISCOVERY state=MISSING handle=null pid=0"),
        )
    }

    @Test
    fun `unrecognized card diagnostics show the Mandarin name and card id`() {
        val message = UiLogFormatter.format(
            "CARD_ACTION_UNRECOGNIZED cardName=钩手拖曳 cardId=CAP_105 " +
                "reason=card-db-missing action=FAIL_CLOSED"
        )

        assertEquals("未识别卡牌 · 钩手拖曳 · ID=CAP_105 · 原因=card-db-missing", message)
        assertFalse(UiLogFormatter.isHiddenFromUi("CARD_ACTION_UNRECOGNIZED cardName=钩手拖曳 cardId=CAP_105"))
    }

    @Test
    fun `safe termination audit stays in the file log only even when repeated`() {
        val repeated = List(3) { "E2E_SAFE_TERMINATE target=Hearthstone.exe pid=${1000 + it}" }

        assertTrue(repeated.all(UiLogFormatter::isHiddenFromUi))
        assertFalse(UiLogFormatter.isHiddenFromUi("E2E_PROCESS_CHECK expected=Hearthstone.exe tasklistFound=true"))
    }

    @Test
    fun `rank ROI evidence is retained in file logs but hidden from compact feed`() {
        assertTrue(UiLogFormatter.isHiddenFromUi("RANK_OCR_ROI provider=PADDLEX screenshot=rank.png"))
        assertFalse(UiLogFormatter.isHiddenFromUi("RANK_OCR_EVIDENCE provider=PADDLEX path=rank.png"))
    }

    @Test
    fun `rank probe diagnostics do not masquerade as an unresolved rank`() {
        val resolved = UiLogFormatter.format(
            "RANK_OCR provider=PADDLEX selectedRank=878 tier=LEGEND rank=878"
        )
        val probe =
            "RANK_OCR_PROBE provider=PADDLEX roi=smallRoi attempted=false " +
                "raw=<not-run> normalized=<not-run> parsedRank=UNKNOWN"

        assertEquals("等级识别 · 传说878级", resolved)
        assertTrue(UiLogFormatter.isHiddenFromUi(probe))
    }

    @Test
    fun `rank policy waiting and skip diagnostics stay out of compact feed`() {
        assertTrue(
            UiLogFormatter.isHiddenFromUi(
                "RANK_POLICY_WAITING_FOR_RANK reason=mulligan-input-not-confirmed action=WAIT"
            )
        )
        assertTrue(
            UiLogFormatter.isHiddenFromUi(
                "RANK_POLICY_SKIP reason=opponent-hero-surrender-already-requested action=SKIP"
            )
        )
    }

    @Test
    fun `Beta appender admits only explicit player action requests`() {
        val appender = ExtraLogAppender()

        assertFalse(appender.shouldShowInUi("LIFECYCLE_HEARTBEAT pause=true", Level.INFO_INT, betaNoiseReduction = true))
        assertFalse(appender.shouldShowInUi(
            "BETA_CANDIDATE_SCREEN_OBSERVATION action=DEFER_MANUAL_PAUSE reason=manual-pause",
            Level.WARN_INT,
            betaNoiseReduction = true,
        ))
        assertFalse(appender.shouldShowInUi("MCTS_DEBUG_CANDIDATE rank=1 score=1.0", Level.INFO_INT, betaNoiseReduction = true))
        assertFalse(appender.shouldShowInUi(
            "MCTS_DEBUG_GLOBAL_PLAN strategy=pirate rootAction=play-card",
            Level.INFO_INT,
            betaNoiseReduction = true,
        ))
        assertFalse(appender.shouldShowInUi(
            "E2E_INPUT_SENDINPUT_SENT pos=(1,2) accepted=true",
            Level.INFO_INT,
            betaNoiseReduction = true,
        ), "low-level dispatch details remain in file evidence, not the operator feed")
        assertFalse(appender.shouldShowInUi(
            "MCTS_EXPERIMENT_ACTION_SKIPPED reason=live-legality-changed-before-dispatch",
            Level.WARN_INT,
            betaNoiseReduction = true,
        ), "internal action-safety diagnostics remain in the file log")
        assertFalse(appender.shouldShowInUi(
            "SURRENDER_ACTION_BLOCKED source=rank rule=mandatory",
            Level.WARN_INT,
            betaNoiseReduction = true,
        ), "automatic safety blocks remain in the detailed log, not as an operator request")
        assertFalse(appender.shouldShowInUi("当前处于：游戏回合阶段", Level.INFO_INT, betaNoiseReduction = true))
        assertFalse(appender.shouldShowInUi(
            "GAME_RESULT_SCREENSHOT outcome=win game=123 path=game-123.png",
            Level.INFO_INT,
            betaNoiseReduction = true,
        ))
        assertTrue(appender.shouldShowInUi(
            "USER_ACTION_REQUIRED message=请登录战网后再继续",
            Level.INFO_INT,
            betaNoiseReduction = true,
        ))
    }

    @Test
    fun `Beta-only UI noise policy leaves RC and Stable logging path unchanged`() {
        val appender = ExtraLogAppender()

        val manualPause = "BETA_CANDIDATE_SCREEN_OBSERVATION action=DEFER_MANUAL_PAUSE reason=manual-pause"
        assertFalse(appender.shouldShowInUi(manualPause, Level.WARN_INT, betaNoiseReduction = true))
        assertTrue(appender.shouldShowInUi(manualPause, Level.WARN_INT, betaNoiseReduction = false))
        assertFalse(appender.shouldShowInUi(
            "E2E_INPUT_SENDINPUT_SENT accepted=true",
            Level.INFO_INT,
            betaNoiseReduction = false,
        ), "non-Beta retains the previous E2E input UI filtering")
    }

    @Test
    fun `Beta UI hides repeated delegated startup waits but keeps actual recovery decisions`() {
        val appender = ExtraLogAppender()
        val delegated =
            "NO_PROGRESS_RECOVERY_DELEGATED reason=process-missing-unbound-log-grace " +
                "owner=beta-startup-failure-monitor dispatch=false"
        val routineWait =
            "NO_PROGRESS_OBSERVED action=WAIT_EXPECTED " +
                "reason=process-missing-unbound-log-grace suppressedRepeats=5"

        assertFalse(appender.shouldShowInUi(delegated, Level.INFO_INT, betaNoiseReduction = true))
        assertFalse(appender.shouldShowInUi(routineWait, Level.WARN_INT, betaNoiseReduction = true))
        listOf(
            "NO_PROGRESS_OBSERVED action=REBIND reason=process-missing-unbound-power-log",
            "NO_PROGRESS_OBSERVED action=RESTART reason=process-missing-unbound-power-log-retry-exhausted-rearmed",
            "NO_PROGRESS_OBSERVED action=WAIT_EXPECTED reason=retry-backoff",
        ).forEach { automaticRecovery ->
            assertFalse(
                appender.shouldShowInUi(automaticRecovery, Level.WARN_INT, betaNoiseReduction = true),
                "automatic recovery decisions are diagnostic, not player action requests",
            )
        }
        val exhaustedRecovery = "STARTUP_STAGE_BLOCKED name=GameStarter action=STOP_STAGE_NO_PAUSE"
        assertTrue(appender.shouldShowInUi(exhaustedRecovery, Level.ERROR_INT, betaNoiseReduction = true))
        assertEquals(
            "自动恢复未能继续，请检查炉石客户端后点击“开始”重试。",
            UiLogFormatter.format(exhaustedRecovery),
        )
        assertTrue(
            appender.shouldShowInUi(routineWait, Level.WARN_INT, betaNoiseReduction = false),
            "RC and Stable retain their existing warning presentation",
        )
    }

    @Test
    fun `Beta UI suppresses technical warning and error details but retains explicit user actions`() {
        val appender = ExtraLogAppender()
        val technical = listOf(
            "DEBUG_OVERRIDE_STARTUP_REFUSED reason=debug-run-hard-cap-refused action=NO_AUTO_REARM",
            "NO_PROGRESS_OBSERVED pid=none window=none powerLog=none position=-1 ageMs=999 " +
                "action=REBIND reason=process-missing-unbound-power-log",
            "NO_PROGRESS_OBSERVED pid=none window=none powerLog=none position=-1 ageMs=999 " +
                "action=RESTART reason=process-missing-unbound-power-log-retry-exhausted-rearmed",
            "STARTUP_SCREEN_PROBE_FAILED attempt=2 provider=OCR reason=timeout",
            "当前处于：游戏回合阶段",
            "GAME_RESULT_SCREENSHOT outcome=win game=123 path=game-123.png",
            "SCREEN_RECOVERY state=GAMEPLAY action=CONTINUE",
        )

        assertTrue(technical.all { message ->
            appender.shouldShowInUi(message, Level.ERROR_INT, betaNoiseReduction = true).not()
        })
        val seasonalReward = "SEASON_RANK_MONTHLY_REWARD_HUMAN_REQUIRED action=MANUAL_PAUSE_NO_INPUT_NO_RESTART"
        val wrongMode = "MATCHMAKING_WRONG_MODE_NOTICE expectedMode=CASUAL operatorRequired=true"
        val login = "BATTLE_NET_LOGIN_REQUIRED reason=session-expired"
        val config = "CONFIGURATION_REQUIRED path=game-and-platform"

        assertTrue(appender.shouldShowInUi(seasonalReward, Level.WARN_INT, betaNoiseReduction = true))
        assertEquals("检测到赛季奖励页面，请手动关闭后恢复脚本。", UiLogFormatter.format(seasonalReward))
        assertTrue(appender.shouldShowInUi(wrongMode, Level.ERROR_INT, betaNoiseReduction = true))
        assertEquals("牌组模式与所选对战模式不匹配，请检查模式并重新选择牌组。", UiLogFormatter.format(wrongMode))
        assertTrue(appender.shouldShowInUi(login, Level.ERROR_INT, betaNoiseReduction = true))
        assertEquals("请登录战网后再继续。", UiLogFormatter.format(login))
        assertTrue(appender.shouldShowInUi(config, Level.ERROR_INT, betaNoiseReduction = true))
        assertEquals("请在设置中填写炉石与战网路径。", UiLogFormatter.format(config))
        val missingPath = "炉石传说路径为空"
        assertTrue(appender.shouldShowInUi(missingPath, Level.ERROR_INT, betaNoiseReduction = true))
        assertEquals("请在设置中填写炉石与战网路径。", UiLogFormatter.format(missingPath))
        val missingStrategy = "未配置卡组策略"
        assertTrue(appender.shouldShowInUi(missingStrategy, Level.WARN_INT, betaNoiseReduction = true))
        assertEquals("尚未配置卡组策略，请在设置中选择策略后再开始。", UiLogFormatter.format(missingStrategy))

        val pluginFailure = "插件加载失败"
        assertTrue(appender.shouldShowInUi(pluginFailure, Level.WARN_INT, betaNoiseReduction = true))
        assertEquals("插件加载失败，请检查插件设置或禁用故障插件后重试。", UiLogFormatter.format(pluginFailure))
        val pluginFailureCode = "PLUGIN_LOAD_FAILED plugin=custom-example"
        assertTrue(appender.shouldShowInUi(pluginFailureCode, Level.WARN_INT, betaNoiseReduction = true))
        assertEquals("插件加载失败，请检查插件设置或禁用故障插件后重试。", UiLogFormatter.format(pluginFailureCode))
    }

    @Test
    fun `Beta technical error filtering does not change RC or Stable admission`() {
        val appender = ExtraLogAppender()
        val technicalError =
            "DEBUG_OVERRIDE_STARTUP_REFUSED reason=debug-run-hard-cap-refused action=NO_AUTO_REARM"

        assertFalse(appender.shouldShowInUi(technicalError, Level.ERROR_INT, betaNoiseReduction = true))
        assertTrue(appender.shouldShowInUi(technicalError, Level.ERROR_INT, betaNoiseReduction = false))
    }

    @Test
    fun `surrender decision feed includes the rule and reason`() {
        val message = UiLogFormatter.format(
            "SURRENDER_POLICY_TRIGGERED stage=CURRENT_RANK_RESOLVED " +
                "rule=rank-ocr-unresolved-surrender reason=rank-unresolved-without-legendary " +
                "tier=UNKNOWN action=SURRENDER"
        )

        assertTrue(message.startsWith("等级策略 · 触发投降"))
        assertTrue(message.contains("rank-unresolved-without-legendary"))
    }

    @Test
    fun `Beta pane admits concise deterministic MCTS card explanations`() {
        val line = "MCTS_DECISION_EXPLANATION 出牌：恩佐斯的副官 — 本回合计划收益最高\n" +
            "备选：出牌：锈水海盗 — 计划排序较低\n后续动作：出牌：伞降咒符"
        val appender = ExtraLogAppender()

        assertTrue(UiLogFormatter.isMctsDecisionExplanation(line))
        assertTrue(appender.shouldShowInUi(line, Level.INFO_INT, betaNoiseReduction = true))
        val formatted = UiLogFormatter.format(line, releaseChannel = "beta")
        assertEquals("出牌：恩佐斯的副官 — 本回合计划收益最高\n备选：出牌：锈水海盗 — 计划排序较低\n后续动作：出牌：伞降咒符", formatted)
        assertFalse(formatted.contains("MCTS_DECISION_EXPLANATION"))
        assertFalse(formatted.contains("GLOBAL_TURN_PLAN"))
        assertFalse(formatted.contains("TOY_518"))
        assertFalse(formatted.contains("entity="))
        assertFalse(formatted.contains("cost="))
    }

    @Test
    fun `MCTS hero attack and missing alternative stay concise`() {
        val formatted = UiLogFormatter.format(
            "MCTS_DECISION_EXPLANATION 攻击敌方英雄\n备选：没有可验证的备选",
            releaseChannel = "beta",
        )
        assertEquals("攻击敌方英雄\n备选：没有可验证的备选", formatted)
        assertFalse(formatted.contains("MCTS_DECISION_EXPLANATION"))
    }

    @Test
    fun `RC and Stable strip MCTS prefix like Beta`() {
        val raw = "MCTS_DECISION_EXPLANATION MCTS决策[GLOBAL_TURN_PLAN] #1选中=打出(TEST_001:测试牌)"
        assertEquals(
            raw.removePrefix("MCTS_DECISION_EXPLANATION "),
            UiLogFormatter.format(raw, releaseChannel = "release-candidate"),
        )
        assertEquals(
            raw.removePrefix("MCTS_DECISION_EXPLANATION "),
            UiLogFormatter.format(raw, releaseChannel = "stable"),
        )
        assertEquals(raw, UiLogFormatter.format(raw, releaseChannel = "nightly"))
    }
}
