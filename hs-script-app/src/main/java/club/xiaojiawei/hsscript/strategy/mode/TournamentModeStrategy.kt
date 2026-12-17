package club.xiaojiawei.hsscript.strategy.mode

import club.xiaojiawei.hsscript.status.ResultScreenProbeTelemetry
import club.xiaojiawei.hsscript.bean.GameRect
import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.listener.log.PowerLogListener
import club.xiaojiawei.hsscript.status.ActionDispatchGate
import club.xiaojiawei.hsscript.status.BetaManualTestDeckSelectionPermit
import club.xiaojiawei.hsscript.status.BetaManualTestPostResultRecoveryProofPolicy
import club.xiaojiawei.hsscript.status.BetaScheduledDeckSelectionPermit
import club.xiaojiawei.hsscript.status.DeckStrategyManager
import club.xiaojiawei.hsscript.status.LifecycleTrace
import club.xiaojiawei.hsscript.status.Mode
import club.xiaojiawei.hsscript.status.PauseStatus
import club.xiaojiawei.hsscript.status.ScriptStatus
import club.xiaojiawei.hsscript.status.ScreenStateRecovery
import club.xiaojiawei.hsscript.status.StartupInputReadiness
import club.xiaojiawei.hsscript.status.StartupDeckModeNavigationPolicy
import club.xiaojiawei.hsscript.status.StartupModeEntryDispatchPolicy
import club.xiaojiawei.hsscript.status.StartupModeEntryReprobePolicy
import club.xiaojiawei.hsscript.status.StrategyDefaultDeckSlotBindings
import club.xiaojiawei.hsscript.status.TournamentModeConfirmation
import club.xiaojiawei.hsscript.status.TournamentModeEntryDispatchGuard
import club.xiaojiawei.hsscript.status.TerminalCleanupQueueResumePolicy
import club.xiaojiawei.hsscript.status.UnknownStateScreenshot
import club.xiaojiawei.hsscript.strategy.mode.MatchmakingDialogRecoveryTaskGate
import club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
import club.xiaojiawei.hsscript.status.surrender.MulliganRankDispatchBarrier
import club.xiaojiawei.hsscript.strategy.AbstractModeStrategy
import club.xiaojiawei.hsscript.utils.ConfigUtil
import club.xiaojiawei.hsscript.utils.ConfigExUtil
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.utils.GameUtil.reconnectAction
import club.xiaojiawei.hsscript.utils.MouseUtil
import club.xiaojiawei.hsscript.utils.SystemUtil
import club.xiaojiawei.hsscriptbase.bean.LRunnable
import club.xiaojiawei.hsscriptbase.config.EXTRA_THREAD_POOL
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.enums.ModeEnum
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.util.RandomUtil
import club.xiaojiawei.hsscriptstrategysdk.DeckStrategy
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 传统对战
 * @author 肖嘉威
 * @date 2022/11/25 12:39
 */
object TournamentModeStrategy : AbstractModeStrategy<Any?>() {
    private val modeEntryDispatchGuard = TournamentModeEntryDispatchGuard()
    private val matchmakingTraceSequence = AtomicLong()
    private val matchmakingDialogRecoveryTaskGate = MatchmakingDialogRecoveryTaskGate()

    val START_RECT: GameRect by lazy { GameRect(0.2586, 0.3459, 0.2706, 0.3794) }

    /** 自动补全不完整套牌确认按钮（新版套牌选择页） */
    val COMPLETE_DECK_CONFIRM_RECT: GameRect by lazy {
        GameRect(-0.1200, -0.0135, 0.0530, 0.1080)
    }

    val ERROR_RECT: GameRect by lazy { GameRect(-0.0397, 0.0325, 0.0856, 0.1249) }

    /** Center point of the lower-center gold button in the visually identified four-card notice. */
    val FOUR_CARD_NOTICE_DISMISS_RECT: GameRect by lazy { GameRect(-0.0200, 0.0200, 0.2050, 0.2450) }

    val CHANGE_MODE_RECT: GameRect by lazy { GameRect(0.2868, 0.3256, -0.4672, -0.4279) }

    val WILD_MODE_RECT: GameRect by lazy { GameRect(-0.3072, -0.1755, -0.1924, -0.0647) }

    val STANDARD_MODE_RECT: GameRect by lazy { GameRect(-0.0691, 0.0612, -0.2446, -0.1097) }

    val CASUAL_MODE_RECT: GameRect by lazy { GameRect(0.1622, 0.2886, -0.1817, -0.0540) }

    @Deprecated("已被移除")
    val CLASSIC_MODE_RECT: GameRect by lazy { GameRect(-0.4278, -0.2557, -0.1769, 0.0014) }

    val TOURNAMENT_MODE_RECT: GameRect by lazy { GameRect(-0.0790, 0.0811, -0.2090, -0.1737) }

    /**
     * 顶栏有限时借用套牌时使用
     */
    val FIRST_DECK_RECT_LIMIT: GameRect by lazy { GameRect(-0.4072, -0.2516, -0.0696, 0.0139) }

    val PREV_DECK_PAGE: GameRect by lazy { GameRect(-0.4755, -0.4473, -0.0302, 0.0095) }

    val BACK_RECT: GameRect by lazy { GameRect(0.4041, 0.4575, 0.4083, 0.4410) }

    val CANCEL_RECT: GameRect by lazy { GameRect(-0.0251, 0.0530, 0.3203, 0.3802) }

    override fun wantEnter() {
        val seed = RandomUtil.rerollSeed()
        log.info { "本局共享随机种子：$seed" }
        addWantEnterTask(
            EXTRA_THREAD_POOL.scheduleWithFixedDelay(
                LRunnable {
                    log.info { "模式入口轮询：当前模式=${Mode.currMode}，暂停=${PauseStatus.isPause}" }
                    if (PauseStatus.isPause) {
                        cancelAllWantEnterTasks()
                    } else if (Mode.currMode == ModeEnum.HUB) {
                        val gameWindow = ScriptStatus.gameHWND
                        val gamePid = GameUtil.findGameProcessIdForDiagnostics()?.toInt()
                        val startupSelectionReady = gameWindow != null && gamePid != null &&
                            StartupInputReadiness.isHubTraditionalBattleSelectionReady(
                                gamePid,
                                gameWindow.toString(),
                                Mode.currMode?.name,
                            )
                        val dispatched = StartupModeEntryDispatchPolicy.dispatchTraditionalBattleIfReady(
                            chooserProofFresh = startupSelectionReady,
                            paused = PauseStatus.isPause,
                            processId = gamePid ?: 0,
                            hwnd = gameWindow?.toString().orEmpty(),
                        ) { action ->
                            log.info {
                                "STARTUP_MODE_ENTRY_ACTION_REQUEST action=$action pid=$gamePid hwnd=$gameWindow"
                            }
                            val accepted = TOURNAMENT_MODE_RECT.lClick(isCancel = false, dispatchAction = action)
                            log.info {
                                "STARTUP_MODE_ENTRY_INPUT_RESULT accepted=$accepted pid=$gamePid hwnd=$gameWindow " +
                                    "action=$action"
                            }
                            accepted
                        }
                        if (!dispatched) {
                            val activeQueue = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
                                LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()
                            val requestFreshProbe = StartupModeEntryReprobePolicy.shouldRequestFreshProbe(
                                pid = gamePid ?: 0,
                                hwnd = gameWindow?.toString().orEmpty(),
                                currentMode = Mode.currMode?.name,
                                currentSessionReady = ScreenStateRecovery.isCurrentGameSessionReadyForStart(),
                                nowMs = System.currentTimeMillis(),
                                working = WorkTimeListener.working,
                                paused = PauseStatus.isPause,
                                chooserProofFresh = startupSelectionReady,
                                activeGame = WarEx.inWar,
                                activeQueue = activeQueue,
                                terminal = GameUtil.isTerminalGameState(),
                            )
                            if (requestFreshProbe) {
                                log.info {
                                    "STARTUP_MODE_ENTRY_REPROBE_REQUESTED reason=chooser-proof-missing-or-stale " +
                                        "pid=${gamePid ?: "none"} hwnd=${gameWindow ?: "none"} mode=${Mode.currMode?.name} " +
                                        "activeQueue=$activeQueue throttleMs=${StartupModeEntryReprobePolicy.MIN_INTERVAL_MS} " +
                                        "action=FRESH_READ_ONLY_PROBE_NO_INPUT"
                                }
                                ScreenStateRecovery.scheduleReadOnlyHubModeChooserReprobe()
                            }
                            log.info {
                                "STARTUP_MODE_ENTRY_WAITING_FOR_PROOF pid=${gamePid ?: "none"} " +
                                    "hwnd=${gameWindow ?: "none"} paused=${PauseStatus.isPause} " +
                                    "chooserProofFresh=$startupSelectionReady reason=" +
                                    "${if (!startupSelectionReady) "chooser-proof-missing" else "input-not-accepted"} " +
                                    "action=NO_INPUT"
                            }
                            return@LRunnable
                        }
                        ScreenStateRecovery.scheduleStartupMenuReprobeAfterModeSelection()
                    } else if (Mode.currMode == ModeEnum.GAME_MODE) {
                        cancelAllWantEnterTasks()
                        BACK_RECT.lClick()
                    } else {
                        cancelAllWantEnterTasks()
                    }
                },
                randomizedModeEntryDelay(),
                randomizedModeEntryInterval(),
                TimeUnit.MILLISECONDS,
            ),
        )
    }

    override fun afterEnter(t: Any?) {
        if (WorkTimeListener.canWork()) {
            val deckStrategy = DeckStrategyManager.currentDeckStrategy
            if (deckStrategy == null) {
                SystemUtil.notice("未配置卡组策略")
                log.warn { "未配置卡组策略" }
                return
            }
            val runMode = DeckStrategyManager.currentRunMode
            if (runMode === RunModeEnum.STANDARD
                || runMode === RunModeEnum.WILD
                || runMode === RunModeEnum.CASUAL
                || runMode === RunModeEnum.TWIST
                || runMode === RunModeEnum.CLASSIC
            ) {
                if (!runMode.isEnable) {
                    log.warn { "${runMode.comment}未启用" }
                    PauseStatus.isPause = false
                    return
                }
                val preSessionModeCorrectionReady = isBetaPreSessionModeCorrectionReady(runMode)
                if (!PowerLogListener.checkPowerLogSize() && !preSessionModeCorrectionReady) {
                    log.info {
                        "TOURNAMENT_MODE_ENTRY_BLOCKED reason=power-log-unbound " +
                            "expectedMode=${runMode.name} action=NO_MODE_INPUT_NO_START " +
                            "preSessionModeCorrectionReady=false"
                    }
                    return
                }
                val dispatchReadiness = modeEntryDispatchGuard.decide(
                    screenConfirmed = ActionDispatchGate.isStartupScreenConfirmedForAction("mouse.left") ||
                        preSessionModeCorrectionReady,
                    nowMs = System.currentTimeMillis(),
                )
                if (!dispatchReadiness.allowed) {
                    if (dispatchReadiness.emitNotice) {
                        log.warn {
                            "TOURNAMENT_MODE_ENTRY_BLOCKED reason=${dispatchReadiness.reason} " +
                                "expectedMode=${runMode.name} strategy=${deckStrategy.id()} " +
                                "suppressed=${dispatchReadiness.suppressedSinceNotice} " +
                                "action=NO_MODE_INPUT_NO_START pause=${PauseStatus.isPause}"
                        }
                        SystemUtil.notice(
                            "The tournament screen could not be verified. Mode selection and Start were not sent; " +
                                "check Hearthstone and click Start to retry.",
                        )
                    }
                    return
                }
                SystemUtil.delayShort()
                clickModeChangeButton()
                SystemUtil.delayShort()
                changeMode(runMode)
                SystemUtil.delayShort()
                val expectedDeckSlot = expectedDeckSlot(deckStrategy)
                if (!TournamentModeConfirmation.confirmBeforeDeckSelection(
                        expectedMode = runMode,
                        deckStrategy = deckStrategy,
                        deckSlot = expectedDeckSlot,
                        shouldContinue = {
                            !WarEx.inWar &&
                                Mode.currMode == ModeEnum.TOURNAMENT &&
                                !PauseStatus.isPause
                        },
                    )
                ) {
                    return
                }
                if (!selectDeckForScheduledBetaStartup(runMode, deckStrategy, expectedDeckSlot)) {
                    log.warn {
                        "MATCHMAKING_BLOCKED reason=deck-selection-input-not-accepted " +
                            "strategy=${deckStrategy.id()} deckSlot=$expectedDeckSlot action=NO_QUEUE_INPUT"
                    }
                    return
                }
                SystemUtil.delayShort()
                startMatching()
            } else {
                addEnteredTask(
                    EXTRA_THREAD_POOL.scheduleWithFixedDelay(
                        LRunnable {
                            if (PauseStatus.isPause) {
                                cancelAllEnteredTasks()
                            } else if (Mode.currMode === ModeEnum.TOURNAMENT) {
                                BACK_RECT.lClick()
                            } else {
                                cancelAllEnteredTasks()
                            }
                        },
                        0,
                        200,
                        TimeUnit.MILLISECONDS,
                    ),
                )
            }
        }
    }

    private fun clickModeChangeButton() {
        log.info { "点击切换模式按钮" }
        // Opening the selector is an input step of the startup mode-selection
        // transaction. A pre-click right-click can close the selector before
        // its target option is dispatched.
        CHANGE_MODE_RECT.lClick(isCancel = false)
    }

    private fun changeMode(runModeEnum: RunModeEnum) {
        when (runModeEnum) {
            RunModeEnum.CLASSIC, RunModeEnum.TWIST -> changeModeToClassic()
            RunModeEnum.STANDARD -> changeModeToStandard()
            RunModeEnum.WILD -> changeModeToWild()
            RunModeEnum.CASUAL -> changeModeToCasual()
            else -> throw RuntimeException("不支持此模式：" + runModeEnum.comment)
        }
    }

    /**
     * Scheduled WILD/CASUAL may reach the exact deck page before Power.log has
     * established a session. Keep the exception scoped to this post-confirmation
     * startup call; recovery and all other selection paths use the normal gate.
     */
    private fun selectDeckForScheduledBetaStartup(
        runMode: RunModeEnum,
        deckStrategy: DeckStrategy,
        deckSlot: Int,
    ): Boolean {
        val betaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta"
        val now = System.currentTimeMillis()
        val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt()
        val hwnd = ScriptStatus.gameHWND
        val currentSessionReady = ScreenStateRecovery.isCurrentGameSessionReadyForStart()
        val freshOnlineMenuReady = pid != null && hwnd != null &&
            !WarEx.inWar && !GameUtil.isTerminalGameState() &&
            GameUtil.isVerifiedCurrentGameWindow(hwnd, pid.toLong()) &&
            StartupInputReadiness.isMenuReady(pid, hwnd.toString(), Mode.currMode?.name)
        if (!betaChannel || runMode !in setOf(RunModeEnum.WILD, RunModeEnum.CASUAL) ||
            DeckStrategyManager.currentRunMode != runMode ||
            DeckStrategyManager.currentDeckStrategy?.id() != deckStrategy.id() ||
            DeckStrategyManager.betaManualTestDeckSelectionLease(now) != null ||
            currentSessionReady || freshOnlineMenuReady
        ) return selectDeck(deckStrategy, deckSlot)

        val expectedSlot = expectedDeckSlot(deckStrategy)
        val activeMatchmaking = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
            LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() ||
            LifecycleTrace.hasRecentMatchmakingInputIntent() &&
            !BetaScheduledDeckSelectionPermit.hasAcceptedDeckPageClick()
        val rankBarrierPending = MandatoryRankSurrenderGuard.isPending() ||
            MulliganRankDispatchBarrier.currentState() != MulliganRankDispatchBarrier.State.IDLE
        val context = BetaScheduledDeckSelectionPermit.Context(
            action = BetaScheduledDeckSelectionPermit.PAGE_ACTION,
            betaChannel = betaChannel,
            strategyId = deckStrategy.id(),
            configuredMode = DeckStrategyManager.currentRunMode?.name,
            deckSlot = deckSlot,
            expectedDeckSlot = expectedSlot,
            pid = pid,
            hwnd = hwnd?.toString(),
            exactWindowVerified = pid != null && hwnd != null &&
                runCatching { GameUtil.isVerifiedCurrentGameWindow(hwnd, pid.toLong()) }.getOrDefault(false),
            freshForegroundSelector = pid != null && hwnd != null &&
                StartupInputReadiness.isForegroundVerifiedDeckSelectionReady(pid, hwnd.toString(), now),
            paused = PauseStatus.isPause,
            working = WorkTimeListener.working,
            currentSessionReady = currentSessionReady,
            freshOnlineMenuReady = freshOnlineMenuReady,
            activeGame = WarEx.inWar || Mode.currMode == ModeEnum.GAMEPLAY || Mode.nextMode == ModeEnum.GAMEPLAY,
            activeMatchmaking = activeMatchmaking,
            terminal = runCatching { GameUtil.isTerminalGameState() }.getOrDefault(true) ||
                MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
            rankBarrierPending = rankBarrierPending,
            nowEpochMs = now,
        )
        return BetaScheduledDeckSelectionPermit.withPermit(context) {
            selectDeck(deckStrategy, deckSlot)
        } ?: run {
            log.warn {
                "BETA_SCHEDULED_DECK_SELECTION_BLOCKED reason=selector-or-runtime-proof-missing " +
                    "mode=${runMode.name} strategy=${deckStrategy.id()} deckSlot=$deckSlot action=NO_QUEUE_INPUT"
            }
            false
        }
    }

    /** Resolve a slot only from a snapshot that belongs to this strategy. */
    fun expectedDeckSlot(deckStrategy: DeckStrategy): Int {
        val snapshot = DeckStrategyManager.currentRuntimeSelectionSnapshot()
        val snapshotSlot = snapshot.deckSlot
            ?.takeIf { it in StrategyDefaultDeckSlotBindings.MIN_DECK_SLOT..StrategyDefaultDeckSlotBindings.MAX_DECK_SLOT }
            ?.takeIf { snapshot.strategyId == deckStrategy.id() }
        val resolved = snapshotSlot
            ?: StrategyDefaultDeckSlotBindings.chooseDeckSlots(
                rule = null,
                strategyId = deckStrategy.id(),
                globalDeckSlots = ConfigExUtil.getChooseDeckPos(),
            ).deckSlots.firstOrNull()
            ?: StrategyDefaultDeckSlotBindings.MIN_DECK_SLOT
        log.info {
            "DECK_SLOT_RESOLVED strategy=${deckStrategy.id()} name=${deckStrategy.name()} " +
                "slot=$resolved snapshotStrategy=${snapshot.strategyId ?: "none"} " +
                "snapshotSlot=${snapshot.deckSlot ?: "none"}"
        }
        return resolved
    }

    /** Used by screen recovery after it has positively identified deck selection. */
    fun recoverDeckSelectionAndStart() {
        val freshStartProofReady = ActionDispatchGate.isFreshConfiguredDeckSelectionStartProofReady()
        val deckStrategy = DeckStrategyManager.currentDeckStrategy
        val runMode = DeckStrategyManager.currentRunMode
        val slot = deckStrategy?.let(::expectedDeckSlot) ?: 0
        dispatchDeckSelectionRecovery(
            freshStartProofReady = freshStartProofReady,
            strategyId = deckStrategy?.id(),
            runMode = runMode,
            deckSlot = slot,
            selectDeck = {
                if (deckStrategy != null && runMode != null) {
                    LifecycleTrace.clearActiveMatchmakingScreenObserved("fresh-deck-selection")
                    selectDeckForScheduledBetaStartup(runMode, deckStrategy, slot)
                } else {
                    false
                }
            },
            waitAfterSelection = { SystemUtil.delayShort() },
            startMatching = { startMatching() },
        )
    }

    /** Shared recovery consumer seam; Start remains strictly downstream of an accepted selection. */
    internal fun dispatchDeckSelectionRecovery(
        freshStartProofReady: Boolean,
        strategyId: String?,
        runMode: RunModeEnum?,
        deckSlot: Int,
        selectDeck: () -> Boolean,
        waitAfterSelection: () -> Unit,
        startMatching: () -> Unit,
    ): Boolean {
        if (!freshStartProofReady) {
            log.warn {
                "DECK_SELECTION_RECOVERY_BLOCKED reason=mode-specific-startup-proof-missing " +
                    "expectedMode=${runMode?.name ?: "UNKNOWN"} action=NO_DECK_SELECTION_NO_START"
            }
            return false
        }
        if (strategyId.isNullOrBlank() || runMode == null || deckSlot !in 1..9) {
            log.warn { "DECK_SELECTION_RECOVERY_SKIPPED reason=missing-runtime-selection" }
            return false
        }
        log.warn {
            "DECK_SELECTION_RECOVERY_APPLY mode=${runMode.name} strategy=$strategyId deckSlot=$deckSlot"
        }
        if (!selectDeck()) {
            log.warn {
                "DECK_SELECTION_RECOVERY_BLOCKED reason=deck-selection-input-not-accepted " +
                    "strategy=$strategyId deckSlot=$deckSlot action=NO_QUEUE_INPUT"
            }
            return false
        }
        waitAfterSelection()
        startMatching()
        return true
    }

    /** Re-enter queue flow after a terminal result observer freshly confirms deck selection. */
    fun resumeAfterTerminalDeckSelection() {
        val shouldResume = TerminalCleanupQueueResumePolicy.shouldResume(
            destinationScreen = "DECK_SELECTION",
            destinationConfirmed = true,
            working = WorkTimeListener.working,
            paused = PauseStatus.isPause,
            inWar = WarEx.inWar,
            mandatoryRankSurrenderPending = MandatoryRankSurrenderGuard.isPending(),
            terminalCleanupPending = MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
            deckStrategyReady = DeckStrategyManager.currentDeckStrategy != null &&
                DeckStrategyManager.currentRunMode != null,
        )
        if (!shouldResume) {
            log.info { "RESULT_PAGE_QUEUE_RESUME_SKIPPED reason=runtime-or-selection-changed" }
            return
        }
        Mode.recover(ModeEnum.TOURNAMENT, "terminal-result-deck-selection", enterStrategy = false)
        cancelAllEnteredTasks()
        log.info { "RESULT_PAGE_QUEUE_RESUME started destination=DECK_SELECTION rankPreflightRequired=true" }
        recoverDeckSelectionAndStart()
    }

    fun selectDeck(deckStrategy: DeckStrategy, deckSlot: Int = expectedDeckSlot(deckStrategy)): Boolean {
//        val decks: List<Deck> = DECKS
//        for (i in decks.indices.reversed()) {
//            val d = decks[i]
//            if (d.code == deckStrategy.deckCode() || d.name == deckStrategy.name()) {
//                log.debug { "找到套牌:" + deckStrategy.name() }
//                break
//            }
//        }
        // A replacement transaction must not inherit a permit from a prior
        // strategy/slot attempt on the same exact client.
        DeckSelectionInputPermit.invalidate()
        log.info { "选择套牌" }

        val manualLease = DeckStrategyManager.betaManualTestDeckSelectionLease()
        if (manualLease != null) {
            val now = System.currentTimeMillis()
            val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt()
            val hwnd = ScriptStatus.gameHWND
            val exactWindow = pid != null && hwnd != null &&
                GameUtil.isVerifiedCurrentGameWindow(hwnd, pid.toLong())
            val currentSessionReady = ScreenStateRecovery.isCurrentGameSessionReadyForStart()
            val terminalState = runCatching { GameUtil.isTerminalGameState() }.getOrDefault(true)
            val terminalCleanupPending = MandatoryRankSurrenderGuard.isTerminalCleanupPending()
            val expectedMode = DeckStrategyManager.currentRunMode?.name
            val freshForegroundSelector = pid != null && hwnd != null &&
                expectedMode != null && StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                    pid, hwnd.toString(), expectedMode, now,
                )
            val freshSameWindowModeStartProof = pid != null && hwnd != null && expectedMode != null &&
                StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                    pid, hwnd.toString(), expectedMode, now,
                )
            val postResultRecoveryProof = BetaManualTestPostResultRecoveryProofPolicy.allows(
                recoveryContextActive = currentSessionReady || terminalState || terminalCleanupPending,
                terminalCleanupPending = terminalCleanupPending,
                terminalPowerLogConfirmed = PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence(),
                exactWindowVerified = exactWindow,
                foregroundVerified = freshForegroundSelector,
                freshSameWindowModeStartProof = freshSameWindowModeStartProof,
            )
            val activeMatchmaking = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
                LifecycleTrace.hasRecentMatchmakingInputIntent() && !postResultRecoveryProof ||
                LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()
            val rankBarrierPending = MandatoryRankSurrenderGuard.isPending() ||
                MulliganRankDispatchBarrier.currentState() != MulliganRankDispatchBarrier.State.IDLE
            val permitContext = BetaManualTestDeckSelectionPermit.Context(
                action = BetaManualTestDeckSelectionPermit.PAGE_ACTION,
                betaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta",
                permitRequestId = manualLease.requestId,
                activeLease = manualLease,
                strategyId = deckStrategy.id(),
                configuredMode = DeckStrategyManager.currentRunMode?.name,
                deckSlot = deckSlot,
                expectedDeckSlot = expectedDeckSlot(deckStrategy),
                pid = pid,
                hwnd = hwnd?.toString(),
                exactWindowVerified = exactWindow,
                freshForegroundSelector = freshForegroundSelector,
                paused = PauseStatus.isPause,
                working = WorkTimeListener.working,
                currentSessionReady = currentSessionReady,
                inWar = WarEx.inWar || Mode.currMode == ModeEnum.GAMEPLAY || Mode.nextMode == ModeEnum.GAMEPLAY,
                activeMatchmaking = activeMatchmaking,
                terminal = GameUtil.isTerminalGameState() || MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
                rankBarrierPending = rankBarrierPending,
                nowEpochMs = now,
                issuedAtEpochMs = now,
                postResultRecoveryProof = postResultRecoveryProof,
            )
            if (DeckStrategyManager.currentDeckStrategy?.id() != deckStrategy.id() ||
                !BetaManualTestDeckSelectionPermit.allows(permitContext) || pid == null || hwnd == null
            ) {
                log.warn {
                    "BETA_MANUAL_TEST_DECK_SELECTION_BLOCKED requestId=${manualLease.requestId} " +
                        "reason=selector-or-runtime-proof-missing strategy=${deckStrategy.id()} slot=$deckSlot"
                }
                return false
            }
            return BetaManualTestDeckSelectionPermit.withPermit(
                requestId = manualLease.requestId,
                strategyId = deckStrategy.id(),
                runMode = manualLease.runMode,
                deckSlot = deckSlot,
                pid = pid,
                hwnd = hwnd.toString(),
                nowEpochMs = now,
            ) {
                val selectionClicks = BetaManualTestDeckSelectionPermit.dispatchPageThenSlot(
                    clickPage = { action -> PREV_DECK_PAGE.lClick(isCancel = false, dispatchAction = action) },
                    clickSlot = { action ->
                        SystemUtil.delayTiny()
                        GameUtil.lClickDeckSlot(deckSlot, dispatchAction = action)
                    },
                )
                val pageAccepted = selectionClicks.pageAccepted
                val slotAccepted = selectionClicks.slotAccepted
                val decision = DeckSelectionDispatchPolicy.decide(pageAccepted, slotAccepted)
                val permitIssued = decision == DeckSelectionDispatchPolicy.Decision.ALLOW_START &&
                    DeckSelectionInputPermit.issue(
                        strategyId = deckStrategy.id(),
                        deckSlot = deckSlot,
                        pid = pid,
                        hwnd = hwnd.toString(),
                        exactWindowVerified = GameUtil.isVerifiedCurrentGameWindow(hwnd, pid.toLong()),
                        now = System.currentTimeMillis(),
                    )
                log.info {
                    "BETA_MANUAL_TEST_DECK_SELECTION requestId=${manualLease.requestId} " +
                        "strategy=${deckStrategy.id()} slot=$deckSlot pageAccepted=$pageAccepted " +
                        "slotAccepted=$slotAccepted permitIssued=$permitIssued"
                }
                decision == DeckSelectionDispatchPolicy.Decision.ALLOW_START && permitIssued
            }
        }

        if (BetaScheduledDeckSelectionPermit.isActive()) {
            val selectionClicks = BetaScheduledDeckSelectionPermit.dispatchPageThenSlot(
                clickPage = { action -> PREV_DECK_PAGE.lClick(isCancel = false, dispatchAction = action) },
                clickSlot = { action ->
                    SystemUtil.delayTiny()
                    GameUtil.lClickDeckSlot(deckSlot, dispatchAction = action)
                },
            )
            val decision = DeckSelectionDispatchPolicy.decide(
                selectionClicks.pageAccepted,
                selectionClicks.slotAccepted,
            )
            val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt()
            val hwnd = ScriptStatus.gameHWND
            val permitIssued = decision == DeckSelectionDispatchPolicy.Decision.ALLOW_START &&
                DeckSelectionInputPermit.issue(
                    strategyId = deckStrategy.id(),
                    deckSlot = deckSlot,
                    pid = pid,
                    hwnd = hwnd?.toString(),
                    exactWindowVerified = hwnd != null && pid != null &&
                        GameUtil.isVerifiedCurrentGameWindow(hwnd, pid.toLong()),
                    now = System.currentTimeMillis(),
                )
            log.info {
                "BETA_SCHEDULED_DECK_SELECTION mode=${DeckStrategyManager.currentRunMode?.name ?: "UNKNOWN"} " +
                    "strategy=${deckStrategy.id()} slot=$deckSlot pageAccepted=${selectionClicks.pageAccepted} " +
                    "slotAccepted=${selectionClicks.slotAccepted} permitIssued=$permitIssued"
            }
            return decision == DeckSelectionDispatchPolicy.Decision.ALLOW_START && permitIssued
        }

        val deckPageAccepted = PREV_DECK_PAGE.lClick(
            isCancel = false,
            dispatchAction = "matchmaking.select-deck",
        )
        if (!deckPageAccepted) {
            log.warn {
                "DECK_SELECTION_INPUT step=deck-page accepted=false " +
                    "strategy=${deckStrategy.id()} deckSlot=$deckSlot action=NO_QUEUE_INPUT"
            }
            return false
        }
        SystemUtil.delayTiny()
        val slotAccepted = GameUtil.lClickDeckSlot(deckSlot)
        val decision = DeckSelectionDispatchPolicy.decide(deckPageAccepted, slotAccepted)
        val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt()
        val hwnd = ScriptStatus.gameHWND
        val permitIssued = decision == DeckSelectionDispatchPolicy.Decision.ALLOW_START &&
            DeckSelectionInputPermit.issue(
                strategyId = deckStrategy.id(),
                deckSlot = deckSlot,
                pid = pid,
                hwnd = hwnd?.toString(),
                exactWindowVerified = hwnd != null && pid != null &&
                    GameUtil.isVerifiedCurrentGameWindow(hwnd, pid.toLong()),
                now = System.currentTimeMillis(),
            )
        log.info {
            "DECK_SELECTION_INPUT step=deck-slot accepted=$slotAccepted " +
                "strategy=${deckStrategy.id()} name=${deckStrategy.name()} deckSlot=$deckSlot " +
                "decision=${decision.name} permitIssued=$permitIssued"
        }
        return decision == DeckSelectionDispatchPolicy.Decision.ALLOW_START && permitIssued
    }

    private fun changeModeToClassic() {
        log.info { "切换至经典模式" }
        CLASSIC_MODE_RECT.lClick(isCancel = false)
    }

    private fun changeModeToStandard() {
        log.info { "切换至标准模式" }
        STANDARD_MODE_RECT.lClick(isCancel = false)
    }

    private fun changeModeToWild() {
        log.info { "切换至狂野模式" }
        WILD_MODE_RECT.lClick(isCancel = false)
    }

    private fun changeModeToCasual() {
        log.info { "切换至休闲模式" }
        CASUAL_MODE_RECT.lClick(isCancel = false)
    }

    /** Open the mode selector only after an exact deck-screen proof; selection needs a fresh next frame. */
    internal fun openModeSelectorAfterVerifiedDeckMismatch(
        proofContext: String = "FRESH_STANDARD_DECK_SCREEN",
    ): Boolean {
        val opened = CHANGE_MODE_RECT.lClick(
            isCancel = false,
            dispatchAction = StartupDeckModeNavigationPolicy.OPEN_SELECTOR_ACTION,
        )
        if (!opened) {
            log.warn { "STARTUP_MODE_CORRECTION action=OPEN_SELECTOR accepted=false target=${DeckStrategyManager.currentRunMode?.name ?: "UNKNOWN"}" }
            return false
        }
        log.warn {
            "STARTUP_MODE_CORRECTION action=OPEN_SELECTOR accepted=true target=${DeckStrategyManager.currentRunMode?.name ?: "UNKNOWN"} " +
                "proof=$proofContext next=FRESH_SELECTOR_CAPTURE action=NO_MODE_SELECTION_NO_START"
        }
        return true
    }

    /** Select the configured mode only after a fresh selector-modal capture and final gate proof. */
    internal fun selectConfiguredModeFromVerifiedModeSelector(): Boolean {
        val configuredMode = DeckStrategyManager.currentRunMode ?: return false
        val target = when (configuredMode) {
            RunModeEnum.STANDARD -> STANDARD_MODE_RECT
            RunModeEnum.WILD -> WILD_MODE_RECT
            RunModeEnum.CASUAL -> CASUAL_MODE_RECT
            else -> return false
        }
        val selected = target.lClick(
            isCancel = false,
            dispatchAction = StartupDeckModeNavigationPolicy.SELECT_CONFIGURED_MODE_ACTION,
        )
        val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt()
        val hwnd = ScriptStatus.gameHWND
        val selectedModeProofRecorded = selected && pid != null && hwnd != null &&
            GameUtil.isVerifiedCurrentGameWindow(hwnd, pid.toLong()).also { verified ->
                if (verified) StartupInputReadiness.recordSelectedTournamentMode(
                    pid, hwnd.toString(), configuredMode.name,
                )
            }
        log.warn {
            "STARTUP_MODE_CORRECTION action=SELECT_CONFIGURED_MODE accepted=$selected target=${configuredMode.name} " +
                "selectedModeProofRecorded=$selectedModeProofRecorded proof=FRESH_SELECTOR_MODAL_WITH_CONFIGURED_OPTION " +
                "next=FRESH_MODE_PROBE_NO_START"
        }
        return selected
    }

    /** Compatibility wrapper for existing Wild-only recovery tests/callers. */
    internal fun selectWildFromVerifiedModeSelector(): Boolean =
        selectConfiguredModeFromVerifiedModeSelector()

    private fun isBetaPreSessionModeCorrectionReady(runMode: RunModeEnum): Boolean {
        if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) != "beta" || runMode != RunModeEnum.CASUAL ||
            PauseStatus.isPause || !WorkTimeListener.working || WarEx.inWar ||
            ScreenStateRecovery.isCurrentGameSessionReadyForStart() ||
            GameUtil.isTerminalGameState() ||
            LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
            LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()
        ) return false
        val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt() ?: return false
        val hwnd = ScriptStatus.gameHWND ?: return false
        return GameUtil.isVerifiedCurrentGameWindow(hwnd, pid.toLong()) &&
            StartupInputReadiness.isDeckSelectionModeNavigationReady(
                pid, hwnd.toString(), expectedMode = runMode.name,
            )
    }

    fun startMatching() {
        val traceId = matchmakingTraceSequence.incrementAndGet()
        val traceStartedNanos = System.nanoTime()
        if (MandatoryRankSurrenderGuard.isTerminalCleanupPending()) {
            DeckSelectionInputPermit.invalidate()
            log.info {
                "MATCHMAKING_BLOCKED trace=$traceId reason=terminal-result-cleanup-pending " +
                    "action=NO_QUEUE_INPUT dispatch=false"
            }
            return
        }
        val selectedStrategy = DeckStrategyManager.currentDeckStrategy
        val selectedSlot = selectedStrategy?.let { expectedDeckSlot(it) }
        val selectedPid = GameUtil.findGameProcessIdForDiagnostics()?.toInt()
        val selectedHwnd = ScriptStatus.gameHWND?.toString()
        val permitAccepted = selectedStrategy != null && selectedSlot != null &&
            DeckSelectionInputPermit.consume(
                strategyId = selectedStrategy.id(),
                deckSlot = selectedSlot,
                pid = selectedPid,
                hwnd = selectedHwnd,
                now = System.currentTimeMillis(),
            )
        if (!permitAccepted) {
            DeckSelectionInputPermit.invalidate()
            log.warn {
                "MATCHMAKING_BLOCKED trace=$traceId reason=deck-selection-input-proof-missing " +
                    "action=NO_QUEUE_INPUT strategy=${selectedStrategy?.id() ?: "none"} " +
                    "deckSlot=${selectedSlot ?: "none"}"
            }
            return
        }
        if (!ActionDispatchGate.isStartupScreenConfirmedForAction("matchmaking.start")) {
            cancelAllEnteredTasks()
            log.warn {
                "MATCHMAKING_BLOCKED trace=$traceId reason=startup-screen-not-confirmed " +
                    "action=NO_QUEUE_INPUT_NO_DECK_COMPLETION pause=${PauseStatus.isPause}"
            }
            return
        }
        log.info { "开始匹配 trace=$traceId" }
        val dispatchMatchmaking = MatchmakingGuardPolicy.runtimeAllowsInput(
            working = WorkTimeListener.working,
            paused = PauseStatus.isPause,
        )
        log.info {
            "MATCHMAKING_GATE stage=PRE_MATCH rankPolicy=POST_MULLIGAN " +
                "mode=${Mode.currMode?.name ?: "NONE"} inWar=${WarEx.inWar} " +
                "working=${WorkTimeListener.working} paused=${PauseStatus.isPause} " +
                "decision=${if (dispatchMatchmaking) "ALLOW" else "DENY"} " +
                "reason=${when {
                    dispatchMatchmaking -> "runtime-active"
                    else -> "runtime-not-active"
                }}"
        }
        if (!dispatchMatchmaking) {
            log.warn {
                "MATCHMAKING_BLOCKED trace=$traceId " +
                    "reason=runtime-not-active " +
                    "action=NO_QUEUE_INPUT"
            }
            return
        }
        logMatchmakingCheckpoint(traceId, "before-start", traceStartedNanos)
        if (abortMatchmakingInputIfNoLongerNeeded(traceId, "before-start-click")) return
        // Keep the upstream entry sequence: Hearthstone may first display the
        // automatic deck-completion dialog.  A single start click can leave
        // the client on the deck-selection page while the script has already
        // logged START_MATCHING, which is not a real state transition.
        val startDispatched = clickMatchmakingStartControl()
        if (!startDispatched) {
            cancelAllEnteredTasks()
            LifecycleTrace.markMatchmakingInputDispatched(dispatchAccepted = false)
            return
        }
        LifecycleTrace.markMatchmakingInputDispatched(dispatchAccepted = true)
        logMatchmakingCheckpoint(traceId, "after-start-click", traceStartedNanos)
        SystemUtil.delayLong()
        if (abortMatchmakingInputIfNoLongerNeeded(traceId, "after-start-click", requireFreshObservation = true)) return
        log.info { "尝试确认自动补全套牌弹窗" }
        logMatchmakingCheckpoint(traceId, "before-complete-deck-click-1", traceStartedNanos)
        if (!clickMatchmakingControl(COMPLETE_DECK_CONFIRM_RECT)) {
            cancelAllEnteredTasks()
            return
        }
        logMatchmakingCheckpoint(traceId, "after-complete-deck-click-1", traceStartedNanos)
        SystemUtil.delayShortMedium()
        if (abortMatchmakingInputIfNoLongerNeeded(traceId, "after-complete-deck-click-1", requireFreshObservation = true)) return
        log.info { "重试确认自动补全套牌弹窗" }
        logMatchmakingCheckpoint(traceId, "before-complete-deck-click-2", traceStartedNanos)
        if (!clickMatchmakingControl(COMPLETE_DECK_CONFIRM_RECT)) {
            cancelAllEnteredTasks()
            return
        }
        logMatchmakingCheckpoint(traceId, "after-complete-deck-click-2", traceStartedNanos)
        SystemUtil.delayShortMedium()
        if (abortMatchmakingInputIfNoLongerNeeded(traceId, "after-complete-deck-click-2", requireFreshObservation = true)) return
        log.info { "确认补全后再次点击开始" }
        logMatchmakingCheckpoint(traceId, "before-final-start-click", traceStartedNanos)
        val finalStartDispatched = clickMatchmakingStartControl()
        if (!finalStartDispatched) {
            cancelAllEnteredTasks()
            LifecycleTrace.markMatchmakingInputDispatched(dispatchAccepted = false)
            return
        }
        LifecycleTrace.markMatchmakingInputDispatched(dispatchAccepted = true)
        logMatchmakingCheckpoint(traceId, "after-final-start-click", traceStartedNanos)
        captureMatchmakingCheckpoint(traceId, "after-final-start-click")
        if (abortMatchmakingInputIfNoLongerNeeded(traceId, "after-final-start-click", requireFreshObservation = true)) return
        generateTimer(traceId)
        scheduleMatchmakingDialogRecovery(traceId)
    }

    private fun abortMatchmakingIfGameStarted(traceId: Long, stage: String): Boolean {
        val evidence = liveGameEvidence()
        if (MatchmakingGuardPolicy.decide(evidence) != MatchmakingGuardPolicy.Decision.ABORT_GAME_STARTED) {
            return false
        }
        cancelAllEnteredTasks()
        log.warn {
            "MATCHMAKING_ABORTED trace=$traceId reason=game-started stage=$stage " +
                "mode=${Mode.currMode?.name ?: "NONE"} inWar=${evidence.inWar} " +
                "warPhase=${evidence.warPhase} gameId=${evidence.gameId.ifBlank { "NONE" }} " +
                "powerLogPosition=${evidence.powerLogPosition}"
        }
        return true
    }

    /**
     * Revalidate immediately before every queue-control input. A visible
     * search screen is authoritative even when Power.log is empty/stale.
     */
    private fun abortMatchmakingInputIfNoLongerNeeded(
        traceId: Long,
        stage: String,
        requireFreshObservation: Boolean = false,
    ): Boolean {
        if (abortMatchmakingIfGameStarted(traceId, stage)) return true
        val observation = runCatching { ScreenStateRecovery.observeFreshScreenForWatchdog() }
            .onFailure { error ->
                log.debug(error) {
                    "MATCHMAKING_INPUT_SCREEN_PROBE_FAILED trace=$traceId stage=$stage"
                }
            }
            .getOrNull()
        val decision = MatchmakingInputGuardPolicy.decide(
            observedScreen = observation?.screen,
            recentActiveSearchEvidence = LifecycleTrace.hasRecentActiveMatchmakingScreen(),
            terminalCleanupPending = PowerLogListener.hasCurrentGameTerminalInputFence(),
            requireFreshObservation = requireFreshObservation,
        )
        if (decision == MatchmakingInputGuardPolicy.Decision.ALLOW_INPUT) return false
        if (decision == MatchmakingInputGuardPolicy.Decision.ABORT_FOR_TERMINAL_CLEANUP) {
            cancelAllEnteredTasks()
            log.warn {
                "MATCHMAKING_INPUT_ABORTED trace=$traceId reason=current-game-terminal-cleanup-pending " +
                    "stage=$stage screen=${observation?.screen ?: "UNKNOWN"} " +
                    "freshObservation=${observation != null} dispatch=false"
            }
            return true
        }
        if (observation?.screen.equals("MATCHMAKING", ignoreCase = true)) {
            LifecycleTrace.markActiveMatchmakingScreenObserved()
        }
        cancelAllEnteredTasks()
        if (decision == MatchmakingInputGuardPolicy.Decision.BLOCK_UNCERTAIN_AFTER_START) {
            log.warn {
                "MATCHMAKING_INPUT_BLOCKED trace=$traceId reason=post-start-screen-unconfirmed " +
                    "stage=$stage freshObservation=false dispatch=false"
            }
            return true
        }
        log.warn {
            "MATCHMAKING_INPUT_BLOCKED trace=$traceId reason=active-search-screen " +
                "stage=$stage screen=${observation?.screen ?: "UNKNOWN"} " +
                "confidence=${observation?.confidence ?: 0} " +
                "freshObservation=${observation != null} powerLogActivity=not-required " +
                "dispatch=false"
        }
        return true
    }

    /** Production seam for the post-Start guard: no uncertain frame may authorize another click. */
    internal fun postStartMatchmakingInputDecisionForTest(
        observedScreen: String?,
        recentActiveSearchEvidence: Boolean,
        terminalCleanupPending: Boolean = false,
    ): MatchmakingInputGuardPolicy.Decision = MatchmakingInputGuardPolicy.decide(
        observedScreen = observedScreen,
        recentActiveSearchEvidence = recentActiveSearchEvidence,
        terminalCleanupPending = terminalCleanupPending,
        requireFreshObservation = true,
    )

    private fun liveGameEvidence(): MatchmakingGuardPolicy.LiveGameEvidence {
        val war = WarEx.war
        val gameId = listOf(war.firstPlayerGameId, war.me.gameId, war.rival.gameId)
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        return MatchmakingGuardPolicy.LiveGameEvidence(
            inWar = WarEx.inWar,
            warPhase = war.currentPhase.name,
            gameId = gameId,
            powerLogPosition = PowerLogListener.logFile?.getPosition() ?: -1L,
        )
    }

    private fun logMatchmakingCheckpoint(traceId: Long, stage: String, startedNanos: Long) {
        val powerLog = PowerLogListener.logFile
        log.info {
            "MATCHMAKING_TRACE trace=$traceId stage=$stage " +
                "elapsedMs=${ResultScreenProbeTelemetry.elapsedMs(startedNanos)} " +
                "mode=${Mode.currMode?.name ?: "NONE"} " +
                "pause=${PauseStatus.isPause} working=${WorkTimeListener.working} " +
                "gameHwnd=${ScriptStatus.gameHWND} " +
                "powerLog=${powerLog?.path() ?: "none"} " +
                "powerPos=${powerLog?.getPosition() ?: -1} " +
                "powerLen=${powerLog?.length() ?: -1}"
        }
    }

    /**
     * Matchmaking controls belong to the normal event-driven path. The old
     * implementation routed every start/confirm/error click through the
     * recovery input path, forcing an eight-attempt foreground recovery even
     * when Hearthstone was already focused.
     *
     * The normal click path still verifies the target window before sending
     * input. The bounded matchmaking popup watchdog remains the fallback when
     * the client genuinely stops progressing.
     */
    private fun clickMatchmakingControl(rect: GameRect): Boolean {
        val pos = rect.getCenterClickPos()
        log.info {
            "MATCHMAKING_INPUT_REQUEST mode=normal pos=(${pos.x},${pos.y}) " +
                "gameHwnd=${ScriptStatus.gameHWND}"
        }
        val accepted = MouseUtil.leftButtonClick(
            pos,
            ScriptStatus.gameHWND,
            dispatchActionOverride = "matchmaking.start",
        )
        log.info {
            "MATCHMAKING_INPUT_RESULT accepted=$accepted pos=(${pos.x},${pos.y}) " +
                "gameHwnd=${ScriptStatus.gameHWND}"
        }
        return accepted
    }

    /** Revalidate the narrow start capability immediately before the physical Start click. */
    internal fun dispatchMatchmakingStartControlIfAuthorized(
        isAuthorized: () -> Boolean,
        dispatchStartControl: () -> Boolean,
    ): Boolean {
        if (!isAuthorized()) {
            log.warn {
                "MATCHMAKING_BLOCKED reason=startup-proof-expired-at-start-click " +
                    "action=NO_QUEUE_INPUT dispatch=false"
            }
            return false
        }
        return dispatchStartControl()
    }

    /**
     * Mint a new, exact deck-selection proof immediately before every Start
     * dispatch.  The first click can open the automatic deck-completion modal;
     * that multi-step flow must never reuse the expiring pre-modal proof or
     * infer queue state from the earlier click intent.
     */
    internal fun dispatchMatchmakingStartControlAfterFreshProof(
        refreshProof: () -> Boolean,
        isAuthorized: () -> Boolean,
        dispatchStartControl: () -> Boolean,
    ): Boolean {
        val refreshed = refreshProof()
        return dispatchMatchmakingStartControlIfAuthorized(
            isAuthorized = { refreshed && isAuthorized() },
            dispatchStartControl = dispatchStartControl,
        )
    }

    private fun clickMatchmakingStartControl(): Boolean {
        // Always re-capture: this covers both the initial click and the final
        // click after deck completion, including the exact proof-expiry race
        // observed in v4.16.784 at ~8 seconds.
        return dispatchMatchmakingStartControlAfterFreshProof(
            refreshProof = { ScreenStateRecovery.refreshFreshDeckSelectionStartProofForMatchmaking() },
            isAuthorized = { ActionDispatchGate.isStartupScreenConfirmedForAction("matchmaking.start") },
            dispatchStartControl = { clickMatchmakingControl(START_RECT) },
        )
    }

    private fun captureMatchmakingCheckpoint(traceId: Long, stage: String) {
        if (System.getProperty("hs.script.e2e") != "true") return
        val evidence = UnknownStateScreenshot.capture(
            category = UnknownStateScreenshot.CATEGORY_POPUP_RECOVERY,
            trigger = "matchmaking-$stage",
            state = "trace=$traceId|mode=${Mode.currMode?.name ?: "NONE"}",
            phase = "tournament-matchmaking",
            label = stage,
        )
        log.info {
            "MATCHMAKING_TRACE_SCREENSHOT trace=$traceId stage=$stage " +
                "path=${evidence?.file?.absolutePath ?: "not-saved"} " +
                "link=${evidence?.link ?: "none"}"
        }
    }

    /**
     * A failed start can leave the exact error modal above deck selection.
     * Probe the live client and click the upstream ERROR_RECT only after a
     * fresh capture positively matches the title, body, and confirm label.
     */
    private fun scheduleMatchmakingDialogRecovery(traceId: Long) {
        if (!matchmakingDialogRecoveryTaskGate.tryAcquire()) {
            log.warn {
                "MATCHMAKING_ERROR_DIALOG_RECOVERY_DEDUPLICATED trace=$traceId " +
                    "reason=existing-recovery-task action=NO_SECOND_PROBE_LOOP"
            }
            return
        }
        var attempts = 0
        var priorClickSent = false
        val retrySupervisor = MatchmakingDialogRecoveryRetrySupervisor()
        lateinit var recoveryTask: ScheduledFuture<*>
        fun stopRecoveryTask() {
            recoveryTask.cancel(false)
            matchmakingDialogRecoveryTaskGate.release()
        }
        recoveryTask = EXTRA_THREAD_POOL.scheduleWithFixedDelay(
            LRunnable {
                if (PauseStatus.isPause || Mode.currMode !== ModeEnum.TOURNAMENT) {
                    stopRecoveryTask()
                    return@LRunnable
                }
                if (abortMatchmakingIfGameStarted(traceId, "popup-recovery")) {
                    stopRecoveryTask()
                    return@LRunnable
                }
                val probe = ScreenStateRecovery.probeStartGameErrorDialogForMatchmaking()
                if (!MatchmakingDialogRecoveryPolicy.countsTowardAttemptBudget(probe.reason)) {
                    log.debug {
                        "MATCHMAKING_ERROR_DIALOG_PROBE_DEFERRED trace=$traceId " +
                            "reason=${probe.reason} attempts=$attempts retryBudgetConsumed=false input=none"
                    }
                    return@LRunnable
                }
                val retryDecision = retrySupervisor.observe(System.currentTimeMillis(), probe.state)
                when (retryDecision.action) {
                    MatchmakingDialogRecoveryRetrySupervisor.Action.WAIT_COOLDOWN -> {
                        if (retryDecision.reason != "cooldown-active") {
                            log.info {
                                "MATCHMAKING_ERROR_DIALOG_COOLDOWN trace=$traceId " +
                                    "reason=${retryDecision.reason} clickAllowed=false pauseRequested=false " +
                                    "retryAfterMs=${retryDecision.retryAfterMs} " +
                                    "freshProbe=${probe.state} probeReason=${probe.reason} " +
                                    "screenshot=${probe.screenshot ?: "none"}"
                            }
                        }
                        return@LRunnable
                    }

                    MatchmakingDialogRecoveryRetrySupervisor.Action.REARMED -> {
                        attempts = 0
                        priorClickSent = false
                        log.warn {
                            "MATCHMAKING_ERROR_DIALOG_REARMED trace=$traceId " +
                                "reason=${retryDecision.reason} evidence=fresh-exact-dialog " +
                                "nextProbeRequired=true clickAllowed=false pauseRequested=false"
                        }
                        return@LRunnable
                    }

                    MatchmakingDialogRecoveryRetrySupervisor.Action.ATTEMPT_ALLOWED -> Unit
                }
                val gameStarted = MatchmakingGuardPolicy.decide(liveGameEvidence()) ==
                    MatchmakingGuardPolicy.Decision.ABORT_GAME_STARTED
                val decision = MatchmakingDialogRecoveryPolicy.decide(
                    context = MatchmakingDialogRecoveryPolicy.Context(
                        paused = PauseStatus.isPause,
                        tournamentMode = Mode.currMode === ModeEnum.TOURNAMENT,
                        gameStarted = gameStarted,
                    ),
                    probe = probe.state,
                    completedAttempts = attempts,
                    priorClickSent = priorClickSent,
                )
                log.info {
                    "MATCHMAKING_ERROR_DIALOG_PROBE trace=$traceId attempt=${attempts + 1} " +
                        "state=${probe.state} provider=${probe.provider} reason=${probe.reason} action=${decision.action} " +
                        "title=${probe.title.ifBlank { "<empty>" }} " +
                        "body=${probe.body.ifBlank { "<empty>" }} " +
                        "confirm=${probe.confirm.ifBlank { "<empty>" }} " +
                        "screenshot=${probe.screenshot ?: "none"}"
                }
                when (decision.action) {
                    MatchmakingDialogRecoveryPolicy.Action.OPERATOR_ACTION_REQUIRED -> {
                        val configuredMode = DeckStrategyManager.currentRunMode?.name
                        TournamentModeConfirmation.reportUnconfirmedDeckSelection(
                            expectedMode = configuredMode,
                            observedMode = if (probe.reason.contains("wild-deck-standard-mode")) "STANDARD" else "UNKNOWN",
                            reason = probe.reason,
                        )
                        log.error {
                            "MATCHMAKING_WRONG_MODE_NOTICE trace=$traceId expectedMode=${configuredMode ?: "UNKNOWN"} " +
                                "state=${probe.state} reason=${probe.reason} " +
                                "action=NO_CLICK_NO_START_NO_PAUSE operatorRequired=true " +
                                "screenshot=${probe.screenshot ?: "none"}"
                        }
                        cancelAllEnteredTasks()
                        stopRecoveryTask()
                    }

                    MatchmakingDialogRecoveryPolicy.Action.CLICK_CONFIRM -> {
                        if (abortMatchmakingIfGameStarted(traceId, "popup-recovery-before-error-click")) {
                            stopRecoveryTask()
                            return@LRunnable
                        }
                        val accepted = MatchmakingDialogRecoveryPolicy.dispatchConfirm(decision) {
                            MouseUtil.leftButtonClickForRecovery(ERROR_RECT.getCenterClickPos())
                        } ?: false
                        attempts++
                        priorClickSent = priorClickSent || accepted
                        log.warn {
                            "MATCHMAKING_ERROR_DIALOG_CLICK trace=$traceId attempt=$attempts " +
                                "inputAccepted=$accepted targetSystemConfirmed=false " +
                                "rect=ERROR_RECT reason=${decision.reason}"
                        }
                    }

                    MatchmakingDialogRecoveryPolicy.Action.DISMISS_KNOWN_NOTICE -> {
                        if (abortMatchmakingIfGameStarted(traceId, "popup-recovery-before-notice-dismissal")) {
                            stopRecoveryTask()
                            return@LRunnable
                        }
                        val accepted = MatchmakingDialogRecoveryPolicy.dispatchKnownNoticeDismissal(decision) {
                            MouseUtil.leftButtonClickForRecovery(FOUR_CARD_NOTICE_DISMISS_RECT.getCenterClickPos())
                        } ?: false
                        attempts++
                        priorClickSent = priorClickSent || accepted
                        log.warn {
                            "MATCHMAKING_NOTICE_MODAL_DISMISS trace=$traceId attempt=$attempts " +
                                "inputAccepted=$accepted target=FOUR_CARD_NOTICE_FOOTER_BUTTON " +
                                "actionEvidence=four-blue-card-markers-plus-gold-footer-and-confirm-line"
                        }
                    }

                    MatchmakingDialogRecoveryPolicy.Action.WAIT_AND_RETRY -> {
                        attempts++
                        log.warn {
                            "MATCHMAKING_ERROR_DIALOG_WAIT trace=$traceId attempt=$attempts " +
                                "reason=${decision.reason} input=none"
                        }
                    }

                    MatchmakingDialogRecoveryPolicy.Action.CONFIRMED_DISMISSED -> {
                        log.warn {
                            "MATCHMAKING_ERROR_DIALOG_CONFIRMED trace=$traceId " +
                                "evidence=fresh-post-click-visual-state input=none"
                        }
                        stopRecoveryTask()
                    }

                    MatchmakingDialogRecoveryPolicy.Action.STOP_NOT_PRESENT -> {
                        log.info {
                            "MATCHMAKING_ERROR_DIALOG_NOT_PRESENT trace=$traceId " +
                                "evidence=positive-non-error-screen input=none"
                        }
                        stopRecoveryTask()
                    }

                    MatchmakingDialogRecoveryPolicy.Action.CANCEL -> {
                        log.info {
                            "MATCHMAKING_ERROR_DIALOG_CANCELLED trace=$traceId reason=${decision.reason} input=none"
                        }
                        stopRecoveryTask()
                    }

                    MatchmakingDialogRecoveryPolicy.Action.EXHAUSTED -> {
                        val evidence = UnknownStateScreenshot.capture(
                            category = UnknownStateScreenshot.CATEGORY_POPUP_RECOVERY,
                            trigger = "matchmaking-popup-recovery-exhausted",
                            state = "mode=${Mode.currMode?.name ?: "NONE"}|attempts=$attempts",
                            phase = "tournament-matchmaking",
                            label = "popup-recovery-exhausted",
                        )
                        val cooldown = retrySupervisor.beginCooldown(System.currentTimeMillis())
                        log.warn {
                            "MATCHMAKING_ERROR_DIALOG_EXHAUSTED trace=$traceId attempts=$attempts " +
                                "pauseRequested=false dispatch=false input=none " +
                                "retryAfterMs=${cooldown.retryAfterMs} " +
                                "screenshot=${evidence?.file?.absolutePath ?: "not-saved"} " +
                                "screenshotLink=${evidence?.link ?: "none"}"
                        }
                    }
                }
            },
            800,
            10_000,
            TimeUnit.MILLISECONDS,
        )
    }

    /**
     * 生成匹配失败时兜底的定时器
     */
    private fun generateTimer(traceId: Long) {
        cancelAllEnteredTasks()
        val matchMaximumTime = if (System.getProperty("hs.script.e2e") == "true") {
            minOf(ConfigUtil.getLong(ConfigEnum.MATCH_MAXIMUM_TIME), 45L)
        } else {
            ConfigUtil.getLong(ConfigEnum.MATCH_MAXIMUM_TIME)
        }
        addEnteredTask(
            EXTRA_THREAD_POOL.schedule(
                LRunnable {
                    if (PauseStatus.isPause || Thread.currentThread().isInterrupted || Mode.currMode === ModeEnum.GAMEPLAY) {
                        cancelAllEnteredTasks()
                    } else if (abortMatchmakingInputIfNoLongerNeeded(traceId, "match-timeout")) {
                        cancelAllEnteredTasks()
                    } else {
                        log.info { "匹配失败，再次匹配中" }
                        SystemUtil.notice("匹配失败，再次匹配中")
//                点击取消匹配按钮
                        if (abortMatchmakingInputIfNoLongerNeeded(traceId, "match-timeout-before-cancel")) return@LRunnable
                        CANCEL_RECT.lClick()
                        SystemUtil.delayLong()
//                点击错误按钮
                        if (abortMatchmakingInputIfNoLongerNeeded(traceId, "match-timeout-before-error")) return@LRunnable
                        // ERROR_RECT is only reachable through the exact-dialog
                        // watchdog above, which verifies disappearance after click.
                        log.info { "MATCHMAKING_TIMEOUT_ERROR_DIALOG_CLICK_SKIPPED reason=exact-dialog-watchdog-only" }
                        if (abortMatchmakingInputIfNoLongerNeeded(traceId, "match-timeout-before-reconnect")) return@LRunnable
                        reconnectAction()
                        val seed = RandomUtil.rerollSeed()
                        log.info { "重新匹配，共享随机种子：$seed" }
                        afterEnter(null)
                    }
                },
                matchMaximumTime,
                TimeUnit.SECONDS,
            ),
        )
    }
}
