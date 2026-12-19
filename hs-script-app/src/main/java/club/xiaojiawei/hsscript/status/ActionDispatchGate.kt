package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
import club.xiaojiawei.hsscript.status.surrender.MulliganRankDispatchBarrier
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.status.ScriptStatus
import club.xiaojiawei.hsscript.status.DeckStrategyManager
import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.listener.log.PowerLogListener
import club.xiaojiawei.hsscriptbase.enums.ModeEnum
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscript.strategy.mode.TournamentModeStrategy
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger

/**
 * The last, process-wide gate before an action can reach the desktop.  Phase
 * checks are useful for deciding what to do, but they are not sufficient when
 * a queued worker races F2.  Every central mouse/surrender path calls this
 * gate immediately before dispatch and again after acquiring its input lock.
 */
object ActionDispatchGate {
    private val terminalCleanupBlockLogThrottle = TerminalCleanupBlockLogThrottle()
    private val startupQuestOverlayDispatchScope = ThreadLocal<Boolean>()
    private val missingGameRecoveryDispatchScope = ThreadLocal<Boolean>()
    private val missingGameRecoveryHandoffCapability = AtomicReference<MissingGameRecoveryHandoffCapability?>()
    private val idleWatchdogRestartHandoffCapability = AtomicReference<IdleWatchdogRestartHandoffCapability?>()
    private val idleWatchdogRestartHandoffTestRuntime = ThreadLocal<IdleWatchdogRestartHandoffTestRuntime?>()
    private val seasonRankAwardDispatchScope = ThreadLocal<String>()
    private val seasonRankAwardDispatchScreenMode = ThreadLocal<String>()
    private const val MISSING_GAME_HANDOFF_CAPABILITY_TTL_MS = 120_000L
    private const val IDLE_WATCHDOG_HANDOFF_CAPABILITY_TTL_MS = 30_000L

    private data class MissingGameRecoveryHandoffCapability(
        val expiresAtMs: Long,
        val stillAuthorized: () -> Boolean,
        val onHandoffAccepted: () -> Boolean,
        val remainingHandoffs: AtomicInteger = AtomicInteger(1),
    )

    private data class IdleWatchdogRestartHandoffCapability(
        val expectedGamePid: Long?,
        val restartGeneration: Long,
        val expiresAtMs: Long,
        val expectedPidStillAbsent: () -> Boolean,
        val restartGenerationMatches: () -> Boolean,
        val stillAuthorized: () -> Boolean,
        val onHandoffAccepted: () -> Unit,
    )

    /**
     * Test-only providers for the final gate.  The production callback still
     * arms and consumes the real one-use capability; this seam only supplies
     * deterministic process/session/guardian facts so the test never touches
     * the shared desktop while a live game may exist in another session.
     */
    private data class IdleWatchdogRestartHandoffTestRuntime(
        val betaChannel: Boolean,
        val gameAlive: Boolean,
        val paused: Boolean,
        val working: Boolean,
        val activeMatchmaking: Boolean,
        val currentSessionReady: Boolean,
        val guardianAuthorized: Boolean,
        val expectedPidStillAbsent: Boolean,
        val restartGenerationMatches: Boolean,
    )

    internal fun <T> withIdleWatchdogRestartHandoffTestRuntime(
        betaChannel: Boolean,
        gameAlive: Boolean,
        paused: Boolean,
        working: Boolean,
        activeMatchmaking: Boolean,
        currentSessionReady: Boolean,
        guardianAuthorized: Boolean,
        expectedPidStillAbsent: Boolean,
        restartGenerationMatches: Boolean,
        block: () -> T,
    ): T {
        val previous = idleWatchdogRestartHandoffTestRuntime.get()
        idleWatchdogRestartHandoffTestRuntime.set(
            IdleWatchdogRestartHandoffTestRuntime(
                betaChannel, gameAlive, paused, working, activeMatchmaking,
                currentSessionReady, guardianAuthorized, expectedPidStillAbsent,
                restartGenerationMatches,
            ),
        )
        return try {
            block()
        } finally {
            if (previous == null) idleWatchdogRestartHandoffTestRuntime.remove()
            else idleWatchdogRestartHandoffTestRuntime.set(previous)
        }
    }

    internal fun isSeasonRankAwardContinueDispatchScoped(): Boolean =
        seasonRankAwardDispatchScope.get() == SeasonRankAwardRecoveryPolicy.DISPATCH_ACTION

    internal fun isSeasonRankAwardChestOpenDispatchScoped(): Boolean =
        seasonRankAwardDispatchScope.get() == SeasonRankAwardRecoveryPolicy.OPEN_CHEST_ACTION

    internal fun isSeasonRankAwardRewardsContinueDispatchScoped(): Boolean =
        seasonRankAwardDispatchScope.get() == SeasonRankAwardRecoveryPolicy.REWARDS_CONTINUE_ACTION

    internal fun seasonRankAwardDispatchMode(): String? = seasonRankAwardDispatchScreenMode.get()

    internal fun isStartupQuestRecoveryFenceBlocking(action: String): Boolean =
        StartupQuestOverlayRecoveryFence.isActive() &&
            !(startupQuestOverlayDispatchScope.get() == true &&
                StartupQuestOverlayDismissPolicy.allowedDispatchAction(action)) &&
            !canBypassStartupQuestForMissingGameRecovery(
                betaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta",
                gameAlive = runCatching { GameUtil.isAliveOfGame() }.getOrDefault(true),
                action = action,
                scopeActive = missingGameRecoveryDispatchScope.get() == true,
            ) && !hasValidMissingGameRecoveryHandoffCapability(action) &&
            !hasValidIdleWatchdogRestartHandoffCapability(action) &&
            !(action in SEASON_RANK_AWARD_ACTIONS && seasonRankAwardDispatchScope.get() == action)

    /**
     * The startup quest fence protects desktop input, but it must not deadlock
     * the Beta guardian when Hearthstone is actually absent.  This is deliberately
     * a pure, narrow predicate so Stable/RC, live-game, and unrelated startup
     * actions cannot inherit the exception.
     */
    internal fun canBypassStartupQuestForMissingGameRecovery(
        betaChannel: Boolean,
        gameAlive: Boolean,
        action: String,
        scopeActive: Boolean,
    ): Boolean = betaChannel && !gameAlive && action == "startup.missing-game-recovery" && scopeActive

    internal fun canAuthorizeBetaMissingGameHandoff(
        betaChannel: Boolean,
        gameAlive: Boolean,
        paused: Boolean,
        working: Boolean,
        activeMatchmaking: Boolean,
        guardianAuthorized: Boolean,
    ): Boolean = betaChannel && !gameAlive && !paused && working && !activeMatchmaking && guardianAuthorized

    /**
     * The idle watchdog may bypass the unresolved startup-quest fence only
     * after it has force-closed the exact Beta Hearthstone process.  This is a
     * separate capability from missing-game recovery: it is one-use, short
     * lived, and the final gate rechecks every runtime fence on the async
     * GameStarter thread.
     */
    internal fun canAuthorizeBetaIdleWatchdogRestartHandoff(
        betaChannel: Boolean,
        gameAlive: Boolean,
        paused: Boolean,
        working: Boolean,
        activeMatchmaking: Boolean,
        currentSessionReady: Boolean,
        guardianAuthorized: Boolean,
        expectedPidStillAbsent: Boolean,
        restartGenerationMatches: Boolean,
    ): Boolean = betaChannel && !gameAlive && !paused && working &&
        !activeMatchmaking && !currentSessionReady && guardianAuthorized &&
        expectedPidStillAbsent && restartGenerationMatches

    internal fun armBetaIdleWatchdogRestartHandoff(
        expectedGamePid: Long?,
        restartGeneration: Long,
        restartGenerationMatches: () -> Boolean,
        expectedPidStillAbsent: () -> Boolean,
        handoffStillAuthorized: () -> Boolean,
        onHandoffAccepted: () -> Unit = {},
    ): Boolean {
        if (expectedGamePid == null || expectedGamePid <= 0L) {
            log.warn {
                "ACTION_BLOCKED action=startup.handoff reason=idle-watchdog-game-pid-unbound dispatch=false"
            }
            return false
        }
        val testRuntime = idleWatchdogRestartHandoffTestRuntime.get()
        val betaChannel = testRuntime?.betaChannel
            ?: (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta")
        val gameAlive = testRuntime?.gameAlive ?: runCatching { GameUtil.isAliveOfGame() }.getOrDefault(true)
        val activeMatchmaking = testRuntime?.activeMatchmaking ?: (
            LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
                LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()
            )
        val currentSessionReady = testRuntime?.currentSessionReady ?: runCatching {
            ScreenStateRecovery.isCurrentGameSessionReadyForStart()
        }.getOrDefault(true)
        val expectedPidAbsent = testRuntime?.expectedPidStillAbsent
            ?: runCatching { expectedPidStillAbsent() }.getOrDefault(false)
        val generationMatches = testRuntime?.restartGenerationMatches
            ?: runCatching { restartGenerationMatches() }.getOrDefault(false)
        val guardianAuthorized = testRuntime?.guardianAuthorized
            ?: runCatching { handoffStillAuthorized() }.getOrDefault(false)
        if (!canAuthorizeBetaIdleWatchdogRestartHandoff(
                betaChannel = betaChannel,
                gameAlive = gameAlive,
                paused = testRuntime?.paused ?: PauseStatus.isPause,
                working = testRuntime?.working ?: WorkTimeListener.working,
                activeMatchmaking = activeMatchmaking,
                currentSessionReady = currentSessionReady,
                guardianAuthorized = guardianAuthorized,
                expectedPidStillAbsent = expectedPidAbsent,
                restartGenerationMatches = generationMatches,
            )
        ) {
            log.warn {
                "ACTION_BLOCKED action=startup.handoff reason=idle-watchdog-handoff-not-authorized " +
                    "channel=${BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL)} gameAlive=$gameAlive " +
                    "pause=${PauseStatus.isPause} working=${WorkTimeListener.working} " +
                    "activeMatchmaking=$activeMatchmaking currentSessionReady=$currentSessionReady " +
                    "expectedPid=${expectedGamePid ?: "none"} expectedPidAbsent=$expectedPidAbsent " +
                    "restartGeneration=$restartGeneration generationMatches=$generationMatches dispatch=false"
            }
            return false
        }
        missingGameRecoveryHandoffCapability.set(null)
        idleWatchdogRestartHandoffCapability.set(
            IdleWatchdogRestartHandoffCapability(
                expectedGamePid = expectedGamePid,
                restartGeneration = restartGeneration,
                expiresAtMs = System.currentTimeMillis() + IDLE_WATCHDOG_HANDOFF_CAPABILITY_TTL_MS,
                expectedPidStillAbsent = expectedPidStillAbsent,
                restartGenerationMatches = restartGenerationMatches,
                stillAuthorized = handoffStillAuthorized,
                onHandoffAccepted = onHandoffAccepted,
            ),
        )
        log.info {
            "ACTION_DISPATCH_CAPABILITY_ARMED action=startup.handoff source=idle-watchdog " +
                "reason=exact-beta-game-terminated restartGeneration=$restartGeneration " +
                "expectedPid=${expectedGamePid ?: "none"} ttlMs=$IDLE_WATCHDOG_HANDOFF_CAPABILITY_TTL_MS"
        }
        return true
    }

    /** Beta-only, no-client recovery entry point. The scope lasts for one gate check. */
    internal fun allowBetaMissingGameRecovery(
        handoffStillAuthorized: (() -> Boolean)? = null,
        onHandoffAccepted: (() -> Boolean)? = null,
    ): Boolean {
        val betaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta"
        val gameAlive = runCatching { GameUtil.isAliveOfGame() }.getOrDefault(true)
        if (!canBypassStartupQuestForMissingGameRecovery(
                betaChannel = betaChannel,
                gameAlive = gameAlive,
                action = "startup.missing-game-recovery",
                scopeActive = true,
            )
        ) {
            log.warn {
                "ACTION_BLOCKED action=startup.missing-game-recovery reason=beta-missing-game-scope-not-authorized " +
                    "channel=${BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL)} gameAlive=$gameAlive dispatch=false"
            }
            return false
        }
        missingGameRecoveryDispatchScope.set(true)
        return try {
            log.info {
                "ACTION_DISPATCH_SCOPE action=startup.missing-game-recovery " +
                    "reason=beta-game-process-absent quest-fence-bypassed dispatch=CONTINUE"
            }
            allow("startup.missing-game-recovery").also { allowed ->
                if (allowed) {
                    idleWatchdogRestartHandoffCapability.set(null)
                    missingGameRecoveryHandoffCapability.set(
                        MissingGameRecoveryHandoffCapability(
                            expiresAtMs = System.currentTimeMillis() + MISSING_GAME_HANDOFF_CAPABILITY_TTL_MS,
                            stillAuthorized = handoffStillAuthorized ?: {
                                !PauseStatus.isPause && WorkTimeListener.working &&
                                    !runCatching { GameUtil.isAliveOfGame() }.getOrDefault(true) &&
                                    !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
                                    !LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()
                            },
                            onHandoffAccepted = onHandoffAccepted ?: { true },
                        ),
                    )
                    log.info {
                        "ACTION_DISPATCH_CAPABILITY_ISSUED action=startup.handoff source=missing-game " +
                            "ttlMs=$MISSING_GAME_HANDOFF_CAPABILITY_TTL_MS maxHandoffs=1 " +
                            "acceptance=permit-issued-not-transport-confirmed"
                    }
                }
            }
        } finally {
            missingGameRecoveryDispatchScope.remove()
        }
    }


    private fun hasValidMissingGameRecoveryHandoffCapability(action: String): Boolean {
        if (action != "startup.handoff") return false
        val capability = missingGameRecoveryHandoffCapability.get() ?: return false
        val valid = System.currentTimeMillis() <= capability.expiresAtMs &&
            capability.remainingHandoffs.get() > 0 &&
            canAuthorizeBetaMissingGameHandoff(
                betaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta",
                gameAlive = runCatching { GameUtil.isAliveOfGame() }.getOrDefault(true),
                paused = PauseStatus.isPause,
                working = WorkTimeListener.working,
                activeMatchmaking = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
                    LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(),
                guardianAuthorized = runCatching { capability.stillAuthorized() }.getOrDefault(false),
            )
        if (!valid) missingGameRecoveryHandoffCapability.compareAndSet(capability, null)
        return valid
    }

    private fun consumeMissingGameRecoveryHandoffCapability(action: String): (() -> Boolean)? {
        if (action != "startup.handoff") return { true }
        val capability = missingGameRecoveryHandoffCapability.get() ?: return null
        if (!hasValidMissingGameRecoveryHandoffCapability(action)) return null
        if (capability.remainingHandoffs.getAndDecrement() <= 0) return null
        return capability.onHandoffAccepted
    }

    private fun hasValidIdleWatchdogRestartHandoffCapability(action: String): Boolean {
        if (action != "startup.handoff") return false
        val capability = idleWatchdogRestartHandoffCapability.get() ?: return false
        val testRuntime = idleWatchdogRestartHandoffTestRuntime.get()
        val valid = capability.expectedGamePid != null && capability.expectedGamePid > 0L &&
            System.currentTimeMillis() <= capability.expiresAtMs &&
            canAuthorizeBetaIdleWatchdogRestartHandoff(
                betaChannel = testRuntime?.betaChannel
                    ?: (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta"),
                gameAlive = testRuntime?.gameAlive
                    ?: runCatching { GameUtil.isAliveOfGame() }.getOrDefault(true),
                paused = testRuntime?.paused ?: PauseStatus.isPause,
                working = testRuntime?.working ?: WorkTimeListener.working,
                activeMatchmaking = testRuntime?.activeMatchmaking ?: (
                    LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
                        LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()
                    ),
                currentSessionReady = testRuntime?.currentSessionReady ?: runCatching {
                    ScreenStateRecovery.isCurrentGameSessionReadyForStart()
                }.getOrDefault(true),
                guardianAuthorized = testRuntime?.guardianAuthorized
                    ?: runCatching { capability.stillAuthorized() }.getOrDefault(false),
                expectedPidStillAbsent = testRuntime?.expectedPidStillAbsent
                    ?: runCatching { capability.expectedPidStillAbsent() }.getOrDefault(false),
                restartGenerationMatches = testRuntime?.restartGenerationMatches
                    ?: runCatching { capability.restartGenerationMatches() }.getOrDefault(false),
            )
        if (!valid) idleWatchdogRestartHandoffCapability.compareAndSet(capability, null)
        return valid
    }

    private fun consumeIdleWatchdogRestartHandoffCapability(action: String): (() -> Unit)? {
        if (action != "startup.handoff") return {}
        val capability = idleWatchdogRestartHandoffCapability.get() ?: return null
        if (!hasValidIdleWatchdogRestartHandoffCapability(action) ||
            !idleWatchdogRestartHandoffCapability.compareAndSet(capability, null)
        ) return null
        return capability.onHandoffAccepted
    }

    /** Test isolation for the process-wide one-use handoff capabilities. */
    internal fun resetRecoveryHandoffCapabilitiesForTest() {
        missingGameRecoveryHandoffCapability.set(null)
        idleWatchdogRestartHandoffCapability.set(null)
    }

    /**
     * A Beta forced restart invalidates any permit issued to the old starter
     * generation before Core begins the serialized close/relaunch boundary.
     * The fresh generation is armed again from Core's after-client-terminated
     * callback, immediately before its starter chain starts.
     */
    internal fun invalidateBetaMissingGameRecoveryHandoffForRestart() {
        missingGameRecoveryHandoffCapability.set(null)
    }

    internal fun dispatchSeasonRankAwardContinue(verifiedScreenMode: String = "HUB", dispatch: () -> Boolean): Boolean {
        return dispatchSeasonRankAwardAction(SeasonRankAwardRecoveryPolicy.DISPATCH_ACTION, verifiedScreenMode, dispatch)
    }

    internal fun dispatchSeasonRankAwardChestOpen(dispatch: () -> Boolean): Boolean =
        dispatchSeasonRankAwardAction(SeasonRankAwardRecoveryPolicy.OPEN_CHEST_ACTION, "HUB", dispatch)

    internal fun dispatchSeasonRankAwardRewardsContinue(
        verifiedScreenMode: String = "HUB",
        dispatch: () -> Boolean,
    ): Boolean = dispatchSeasonRankAwardAction(
        SeasonRankAwardRecoveryPolicy.REWARDS_CONTINUE_ACTION, verifiedScreenMode, dispatch,
    )

    private fun dispatchSeasonRankAwardAction(action: String, verifiedScreenMode: String, dispatch: () -> Boolean): Boolean {
        if (seasonRankAwardDispatchScope.get() != null) return false
        seasonRankAwardDispatchScope.set(action)
        seasonRankAwardDispatchScreenMode.set(verifiedScreenMode)
        return try {
            dispatch()
        } finally {
            seasonRankAwardDispatchScope.remove()
            seasonRankAwardDispatchScreenMode.remove()
        }
    }

    private val SEASON_RANK_AWARD_ACTIONS = setOf(
        SeasonRankAwardRecoveryPolicy.DISPATCH_ACTION,
        SeasonRankAwardRecoveryPolicy.OPEN_CHEST_ACTION,
        SeasonRankAwardRecoveryPolicy.REWARDS_CONTINUE_ACTION,
    )

    /** Mirrors normal-input startup readiness without emitting a block log or dispatching input. */
    internal fun isStartupScreenConfirmedForAction(action: String): Boolean {
        if (StartupQuestOverlayRecoveryFence.isActive()) return false
        val currentSessionReady = runCatching { ScreenStateRecovery.isCurrentGameSessionReadyForStart() }
            .getOrDefault(false)
        val gameWindow = ScriptStatus.gameHWND
        val processId = runCatching { GameUtil.findGameProcessIdForDiagnostics()?.toInt() }.getOrNull()
        val freshOnlineMenuReady = processId != null && gameWindow != null &&
            !WarEx.inWar && !runCatching { GameUtil.isTerminalGameState() }.getOrDefault(true) &&
            runCatching { GameUtil.isVerifiedCurrentGameWindow(gameWindow) }.getOrDefault(false) &&
            StartupInputReadiness.isMenuReady(processId, gameWindow.toString(), Mode.currMode?.name)
        val exactGameWindowVerified = gameWindow != null &&
            runCatching { GameUtil.isVerifiedCurrentGameWindow(gameWindow) }.getOrDefault(false)
        val freshDeckSelectionStartReady = action == "matchmaking.start" && processId != null && gameWindow != null &&
            StartupInputAuthorizationPolicy.allowsDeckSelectionStart(
                action = action,
                processId = processId,
                hwnd = gameWindow.toString(),
                exactWindowVerified = exactGameWindowVerified,
                freshDeckSelectionStartReady = StartupInputReadiness.isDeckSelectionStartReady(
                    processId,
                    gameWindow.toString(),
                ),
            )
        val selectedModeStartPermitValid = action == "matchmaking.start" && processId != null && gameWindow != null &&
            exactGameWindowVerified && DeckStrategyManager.currentRunMode != null &&
            StartupInputReadiness.hasSelectedTournamentModeStartPermit(
                processId, gameWindow.toString(), DeckStrategyManager.currentRunMode?.name,
            )
        val freshDeckSelectionSelectReady = freshDeckSelectionSelectReady(
            action, processId, gameWindow, exactGameWindowVerified,
            PauseStatus.isPause, WorkTimeListener.working,
        )
        val manualDeckSelectionPermitValid = betaManualTestDeckSelectionPermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady,
            PauseStatus.isPause, WorkTimeListener.working,
        )
        val scheduledDeckSelectionPermitValid = betaScheduledDeckSelectionPermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady, freshOnlineMenuReady,
            PauseStatus.isPause, WorkTimeListener.working,
        )
        val startupDeckSelectionModeNavigationReady = startupDeckSelectionModeNavigationReady(
            action, processId, gameWindow?.toString(), exactGameWindowVerified, currentSessionReady,
        )
        val seasonRankAwardContinuePermitValid = seasonRankAwardContinuePermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady,
            PauseStatus.isPause, WorkTimeListener.working,
        )
        val seasonRankAwardChestOpenPermitValid = seasonRankAwardChestOpenPermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady,
            PauseStatus.isPause, WorkTimeListener.working,
        )
        val seasonRankAwardRewardsContinuePermitValid = seasonRankAwardRewardsContinuePermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady,
            PauseStatus.isPause, WorkTimeListener.working,
        )
        return StartupInputAuthorizationPolicy.allows(
            action = action,
            currentSessionReady = currentSessionReady,
            freshOnlineMenuReady = freshOnlineMenuReady,
            freshDeckSelectionStartReady = freshDeckSelectionStartReady,
            freshDeckSelectionSelectReady = freshDeckSelectionSelectReady,
            selectedModeStartPermitValid = selectedModeStartPermitValid,
            betaManualTestDeckSelectionPermitValid = manualDeckSelectionPermitValid,
            betaScheduledDeckSelectionPermitValid = scheduledDeckSelectionPermitValid,
            startupDeckSelectionModeNavigationReady = startupDeckSelectionModeNavigationReady,
            seasonRankAwardContinuePermitValid = seasonRankAwardContinuePermitValid,
            seasonRankAwardChestOpenPermitValid = seasonRankAwardChestOpenPermitValid,
            seasonRankAwardRewardsContinuePermitValid = seasonRankAwardRewardsContinuePermitValid,
        )
    }

    /** Recovery-specific readiness: generic session/menu proof cannot stand in for configured-mode deck proof. */
    internal fun isFreshConfiguredDeckSelectionStartProofReady(): Boolean {
        val gameWindow = ScriptStatus.gameHWND ?: return false
        val processId = runCatching { GameUtil.findGameProcessIdForDiagnostics()?.toInt() }.getOrNull()
            ?: return false
        if (WarEx.inWar || Mode.currMode == ModeEnum.GAMEPLAY || Mode.nextMode == ModeEnum.GAMEPLAY ||
            MandatoryRankSurrenderGuard.isPending() || MandatoryRankSurrenderGuard.isTerminalCleanupPending() ||
            runCatching { GameUtil.isVerifiedCurrentGameWindow(gameWindow) }.getOrDefault(false).not() ||
            !StartupInputReadiness.isDeckSelectionStartReady(processId, gameWindow.toString())
        ) return false
        val terminal = runCatching { GameUtil.isTerminalGameState() }.getOrDefault(true)
        val mode = DeckStrategyManager.currentRunMode?.name ?: return false
        return !terminal || (PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence() &&
            StartupInputReadiness.isPostResultDeckSelectionStartReady(
                processId, gameWindow.toString(), mode,
            ))
    }

    private fun startupDeckSelectionModeNavigationReady(
        action: String,
        processId: Int?,
        hwnd: String?,
        exactWindowVerified: Boolean,
        currentSessionReady: Boolean,
    ): Boolean {
        val activeGame = currentSessionReady || WarEx.inWar ||
            Mode.currMode == ModeEnum.GAMEPLAY || Mode.nextMode == ModeEnum.GAMEPLAY
        val activeMatchmaking = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
            LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()
        val terminal = MandatoryRankSurrenderGuard.isPending() ||
            MandatoryRankSurrenderGuard.isTerminalCleanupPending() ||
            PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence()
        val expectedCorrectionMode = if (action in setOf(
                StartupDeckModeNavigationPolicy.OPEN_SELECTOR_ACTION,
                StartupDeckModeNavigationPolicy.SELECT_WILD_ACTION,
                StartupDeckModeNavigationPolicy.SELECT_CONFIGURED_MODE_ACTION,
            )
        ) DeckStrategyManager.currentRunMode?.name else null
        val modeNavigationProofFresh = when (action) {
            StartupDeckModeNavigationPolicy.SELECT_WILD_ACTION -> processId != null && !hwnd.isNullOrBlank() &&
                StartupInputReadiness.isWildModeSelectorControlReady(processId, hwnd)
            StartupDeckModeNavigationPolicy.SELECT_CONFIGURED_MODE_ACTION -> processId != null && !hwnd.isNullOrBlank() &&
                expectedCorrectionMode != null && StartupInputReadiness.isConfiguredModeSelectorControlReady(
                    processId, hwnd, expectedCorrectionMode,
                )
            else -> processId != null && !hwnd.isNullOrBlank() &&
                StartupInputReadiness.isDeckSelectionModeNavigationReady(
                    processId, hwnd, expectedMode = expectedCorrectionMode,
                )
        }
        return processId != null && !hwnd.isNullOrBlank() &&
            StartupDeckModeNavigationPolicy.allowsDispatch(
                action = action,
                proofFresh = modeNavigationProofFresh,
                exactWindowVerified = exactWindowVerified,
                currentSessionReady = currentSessionReady,
                activeGame = activeGame,
                activeMatchmaking = activeMatchmaking,
                terminal = terminal,
            )
    }

    /**
     * Pre-session deck page/slot selection on every channel. Beta had a
     * scheduled-startup permit for this; RC/Stable fell through to the
     * generic select action, which required a non-empty Power.log session
     * that cannot exist before the first game. Require the stricter
     * foreground-verified configured-mode deck proof plus the same
     * active-game/queue/terminal/rank fences as the Beta permits. A stale
     * matchmaking input intent is not fenced here: the fresh same-window
     * deck proof already superseded it during queue reconciliation.
     */
    private fun freshDeckSelectionSelectReady(
        action: String,
        processId: Int?,
        gameWindow: com.sun.jna.platform.win32.WinDef.HWND?,
        exactWindowVerified: Boolean,
        paused: Boolean,
        working: Boolean,
    ): Boolean {
        if (action != "matchmaking.select-deck" || paused || !working) return false
        val hwnd = gameWindow?.toString()
        val expectedMode = DeckStrategyManager.currentRunMode?.name
        return processId != null && processId > 0 && gameWindow != null && !hwnd.isNullOrBlank() &&
            exactWindowVerified &&
            runCatching { GameUtil.isVerifiedCurrentGameWindow(gameWindow, processId.toLong()) }
                .getOrDefault(false) &&
            expectedMode in StartupInputReadiness.CONFIRMABLE_TOURNAMENT_MODES &&
            StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                processId, hwnd, expectedMode!!,
            ) &&
            !WarEx.inWar && Mode.currMode != ModeEnum.GAMEPLAY && Mode.nextMode != ModeEnum.GAMEPLAY &&
            !runCatching { GameUtil.isTerminalGameState() }.getOrDefault(true) &&
            !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
            !LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() &&
            !MandatoryRankSurrenderGuard.isPending() &&
            !MandatoryRankSurrenderGuard.isTerminalCleanupPending() &&
            MulliganRankDispatchBarrier.currentState() == MulliganRankDispatchBarrier.State.IDLE
    }

    private fun betaManualTestDeckSelectionPermitValid(
        action: String,
        processId: Int?,
        gameWindow: com.sun.jna.platform.win32.WinDef.HWND?,
        exactWindowVerified: Boolean,
        currentSessionReady: Boolean,
        paused: Boolean,
        working: Boolean,
    ): Boolean {
        if (!BetaManualTestDeckSelectionPermit.isSelectionAction(action)) return false
        val now = System.currentTimeMillis()
        val strategy = DeckStrategyManager.currentDeckStrategy
        val hwnd = gameWindow?.toString()
        val expectedSlot = strategy?.let {
            runCatching { TournamentModeStrategy.expectedDeckSlot(it) }.getOrNull()
        } ?: 0
        val terminalState = runCatching { GameUtil.isTerminalGameState() }.getOrDefault(true)
        val terminalCleanupPending = MandatoryRankSurrenderGuard.isTerminalCleanupPending()
        val expectedMode = DeckStrategyManager.currentRunMode?.name
        val freshForegroundSelector = processId != null && !hwnd.isNullOrBlank() &&
            expectedMode != null && StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                processId, hwnd, expectedMode, now,
            )
        val freshSameWindowModeStartProof = processId != null && !hwnd.isNullOrBlank() &&
            expectedMode != null && StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                processId, hwnd, expectedMode, now,
            )
        val postResultRecoveryProof = BetaManualTestPostResultRecoveryProofPolicy.allows(
            recoveryContextActive = currentSessionReady || terminalState || terminalCleanupPending,
            terminalCleanupPending = terminalCleanupPending,
            terminalPowerLogConfirmed = PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence(),
            exactWindowVerified = exactWindowVerified,
            foregroundVerified = freshForegroundSelector,
            freshSameWindowModeStartProof = freshSameWindowModeStartProof,
        )
        val activeMatchmaking = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
            LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() ||
            LifecycleTrace.hasRecentMatchmakingInputIntent() && !postResultRecoveryProof &&
            !BetaManualTestDeckSelectionPermit.hasAcceptedDeckPageClick()
        val rankBarrierPending = MandatoryRankSurrenderGuard.isPending() ||
            MulliganRankDispatchBarrier.currentState() != MulliganRankDispatchBarrier.State.IDLE
        return allowsBetaManualTestDeckSelectionAction(
            BetaManualTestDeckSelectionPermit.Context(
                action = action,
                betaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta",
                permitRequestId = BetaManualTestDeckSelectionPermit.currentRequestId(),
                activeLease = DeckStrategyManager.betaManualTestDeckSelectionLease(now),
                strategyId = strategy?.id(),
                configuredMode = DeckStrategyManager.currentRunMode?.name,
                deckSlot = BetaManualTestDeckSelectionPermit.currentDeckSlot() ?: 0,
                expectedDeckSlot = expectedSlot,
                pid = processId,
                hwnd = hwnd,
                exactWindowVerified = exactWindowVerified && processId != null && gameWindow != null &&
                    runCatching { GameUtil.isVerifiedCurrentGameWindow(gameWindow, processId.toLong()) }
                        .getOrDefault(false),
                freshForegroundSelector = freshForegroundSelector,
                paused = paused,
                working = working,
                currentSessionReady = currentSessionReady,
                inWar = WarEx.inWar || Mode.currMode == ModeEnum.GAMEPLAY || Mode.nextMode == ModeEnum.GAMEPLAY,
                activeMatchmaking = activeMatchmaking,
                terminal = runCatching { GameUtil.isTerminalGameState() }.getOrDefault(true) ||
                    MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
                rankBarrierPending = rankBarrierPending,
                nowEpochMs = now,
                issuedAtEpochMs = BetaManualTestDeckSelectionPermit.currentIssuedAtEpochMs() ?: Long.MIN_VALUE,
                postResultRecoveryProof = postResultRecoveryProof,
            ),
        )
    }

    internal fun allowsBetaManualTestDeckSelectionAction(
        context: BetaManualTestDeckSelectionPermit.Context,
    ): Boolean = BetaManualTestDeckSelectionPermit.allowsDispatch(context)

    private fun betaScheduledDeckSelectionPermitValid(
        action: String,
        processId: Int?,
        gameWindow: com.sun.jna.platform.win32.WinDef.HWND?,
        exactWindowVerified: Boolean,
        currentSessionReady: Boolean,
        freshOnlineMenuReady: Boolean,
        paused: Boolean,
        working: Boolean,
    ): Boolean {
        if (!BetaScheduledDeckSelectionPermit.isSelectionAction(action)) return false
        val now = System.currentTimeMillis()
        val strategy = DeckStrategyManager.currentDeckStrategy
        val hwnd = gameWindow?.toString()
        val expectedSlot = strategy?.let {
            runCatching { TournamentModeStrategy.expectedDeckSlot(it) }.getOrNull()
        } ?: 0
        val activeMatchmaking = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
            LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() ||
            LifecycleTrace.hasRecentMatchmakingInputIntent() &&
            !BetaScheduledDeckSelectionPermit.hasAcceptedDeckPageClick()
        val rankBarrierPending = MandatoryRankSurrenderGuard.isPending() ||
            MulliganRankDispatchBarrier.currentState() != MulliganRankDispatchBarrier.State.IDLE
        return BetaScheduledDeckSelectionPermit.isValid(
            BetaScheduledDeckSelectionPermit.Context(
                action = action,
                betaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta",
                strategyId = strategy?.id(),
                configuredMode = DeckStrategyManager.currentRunMode?.name,
                deckSlot = expectedSlot,
                expectedDeckSlot = expectedSlot,
                pid = processId,
                hwnd = hwnd,
                exactWindowVerified = exactWindowVerified && processId != null && gameWindow != null &&
                    runCatching { GameUtil.isVerifiedCurrentGameWindow(gameWindow, processId.toLong()) }
                        .getOrDefault(false),
                freshForegroundSelector = processId != null && !hwnd.isNullOrBlank() &&
                    StartupInputReadiness.isForegroundVerifiedDeckSelectionReady(processId, hwnd, now),
                paused = paused,
                working = working,
                currentSessionReady = currentSessionReady,
                freshOnlineMenuReady = freshOnlineMenuReady,
                activeGame = WarEx.inWar || Mode.currMode == ModeEnum.GAMEPLAY || Mode.nextMode == ModeEnum.GAMEPLAY,
                activeMatchmaking = activeMatchmaking,
                terminal = runCatching { GameUtil.isTerminalGameState() }.getOrDefault(true) ||
                    MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
                rankBarrierPending = rankBarrierPending,
                nowEpochMs = now,
            ),
        )
    }

    fun allow(
        action: String,
        recoveryCapability: MandatoryRankSurrenderGuard.RecoveryCapability? = null,
        terminalCleanupCapability: MandatoryRankSurrenderGuard.TerminalCleanupCapability? = null,
        rankSurrenderCapability: MulliganRankDispatchBarrier.SurrenderCapability? = null,
    ): Boolean {
        if (isStartupQuestRecoveryFenceBlocking(action)) {
            log.warn {
                "ACTION_BLOCKED action=$action reason=startup-quest-overlay-unresolved " +
                    "pause=${PauseStatus.isPause} working=${WorkTimeListener.working} dispatch=false"
            }
            return false
        }
        if (action.startsWith("startup.")) {
            val gameAlive = runCatching { GameUtil.isAliveOfGame() }.getOrDefault(true)
            // The cleanup capability is minted only after complete terminal
            // proof was accepted. Once the client process is gone, its session
            // log may no longer be bindable and its inWar/screen telemetry is
            // stale; retain a pending rank surrender as a hard fence.
            val acceptedCleanupProof = !MandatoryRankSurrenderGuard.isPending() &&
                MandatoryRankSurrenderGuard.isTerminalCleanupPending()
            val activeMatchmaking = gameAlive && LifecycleTrace.hasRecentActiveMatchmakingScreen()
            val currentPowerLogProof = gameAlive && PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence()
            val terminalProof = currentPowerLogProof || (!gameAlive && acceptedCleanupProof)
            if (reconcileStartupMissingGameTerminalCleanupFence(gameAlive, acceptedCleanupProof) ||
                reconcileMissingGameTerminalCleanupFence(gameAlive, WarEx.inWar, activeMatchmaking, terminalProof)
            ) {
                log.warn {
                    "MISSING_GAME_TERMINAL_CLEANUP_FENCE_RELEASED " +
                        "proof=${if (acceptedCleanupProof && !currentPowerLogProof) "previously-accepted-current-game-terminal" else "current-powerlog-terminal"} " +
                        "gameAlive=false inWar=${WarEx.inWar} activeMatchmaking=$activeMatchmaking " +
                        "powerLogProof=$currentPowerLogProof pause=${PauseStatus.isPause} dispatchAction=$action"
                }
            }
        }
        val paused = PauseStatus.isPause
        val working = WorkTimeListener.working
        val mandatoryRankSurrenderPending = MandatoryRankSurrenderGuard.isPending()
        val currentSessionReady = runCatching { ScreenStateRecovery.isCurrentGameSessionReadyForStart() }
            .getOrDefault(false)
        val gameWindow = ScriptStatus.gameHWND
        val processId = runCatching { GameUtil.findGameProcessIdForDiagnostics()?.toInt() }.getOrNull()
        val freshOnlineMenuReady = processId != null && gameWindow != null &&
            !WarEx.inWar && !runCatching { GameUtil.isTerminalGameState() }.getOrDefault(true) &&
            runCatching { GameUtil.isVerifiedCurrentGameWindow(gameWindow) }.getOrDefault(false) &&
            StartupInputReadiness.isMenuReady(
                processId,
                gameWindow.toString(),
                Mode.currMode?.name,
            )
        val exactGameWindowVerified = gameWindow != null &&
            runCatching { GameUtil.isVerifiedCurrentGameWindow(gameWindow) }.getOrDefault(false)
        val freshDeckSelectionStartReady = StartupInputAuthorizationPolicy.allowsDeckSelectionStart(
            action = action,
            processId = processId,
            hwnd = gameWindow?.toString(),
            exactWindowVerified = exactGameWindowVerified,
            freshDeckSelectionStartReady = processId != null && gameWindow != null &&
                StartupInputReadiness.isDeckSelectionStartReady(processId, gameWindow.toString()),
        )
        val startupTraditionalBattleSelectionReady = StartupInputAuthorizationPolicy
            .allowsHubTraditionalBattleSelection(
                action = action,
                processId = processId,
                hwnd = gameWindow?.toString(),
                exactWindowVerified = exactGameWindowVerified,
                freshHubChooserReady = processId != null && gameWindow != null &&
                    StartupInputReadiness.isHubTraditionalBattleSelectionReady(
                        processId,
                        gameWindow.toString(),
                        Mode.currMode?.name,
                    ),
                currentSessionReady = currentSessionReady,
                activeGame = WarEx.inWar || Mode.currMode == ModeEnum.GAMEPLAY || Mode.nextMode == ModeEnum.GAMEPLAY,
                activeMatchmaking = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
                    LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(),
                terminal = GameUtil.isTerminalGameState() || MandatoryRankSurrenderGuard.isPending() ||
                    MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
            )
        val startupDeckSelectionModeNavigationReady = startupDeckSelectionModeNavigationReady(
            action, processId, gameWindow?.toString(), exactGameWindowVerified, currentSessionReady,
        )
        val seasonRankAwardContinuePermitValid = seasonRankAwardContinuePermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady, paused, working,
        )
        val seasonRankAwardChestOpenPermitValid = seasonRankAwardChestOpenPermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady, paused, working,
        )
        val seasonRankAwardRewardsContinuePermitValid = seasonRankAwardRewardsContinuePermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady, paused, working,
        )
        val selectedModeStartPermitValid = action == "matchmaking.start" && processId != null && gameWindow != null &&
            exactGameWindowVerified && DeckStrategyManager.currentRunMode != null &&
            StartupInputReadiness.hasSelectedTournamentModeStartPermit(
                processId, gameWindow.toString(), DeckStrategyManager.currentRunMode?.name,
            )
        val freshDeckSelectionSelectReady = freshDeckSelectionSelectReady(
            action, processId, gameWindow, exactGameWindowVerified, paused, working,
        )
        val manualDeckSelectionPermitValid = betaManualTestDeckSelectionPermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady, paused, working,
        )
        val scheduledDeckSelectionPermitValid = betaScheduledDeckSelectionPermitValid(
            action, processId, gameWindow, exactGameWindowVerified, currentSessionReady, freshOnlineMenuReady,
            paused, working,
        )
        val startupGateAllowed = StartupInputAuthorizationPolicy.allows(
            action = action,
            currentSessionReady = currentSessionReady,
            freshOnlineMenuReady = freshOnlineMenuReady,
            reconnectPermitValid = StartupInputReadiness.hasReconnectPermit(),
            terminalCleanupCapabilityValid =
                MandatoryRankSurrenderGuard.isTerminalCleanupCapabilityValid(terminalCleanupCapability),
            rankSurrenderCapabilityValid = action == "surrender.request" &&
                MulliganRankDispatchBarrier.isSurrenderCapabilityValid(rankSurrenderCapability),
            startupTraditionalBattleSelectionReady = startupTraditionalBattleSelectionReady,
            startupNoticeDismissPermitValid = action == StartupNoticeRecoveryPolicy.DISPATCH_ACTION &&
                processId != null && gameWindow != null &&
                StartupInputReadiness.hasNoticeDismissPermit(
                    processId,
                    gameWindow.toString(),
                    System.currentTimeMillis(),
                ),
            betaResultConfirmationPermitValid = action == BetaStartupResultConfirmationPolicy.DISPATCH_ACTION &&
                processId != null && gameWindow != null &&
                StartupInputReadiness.hasBetaResultConfirmationPermit(
                    processId,
                    gameWindow.toString(),
                    System.currentTimeMillis(),
                ),
            startupQuestOverlayDismissPermitValid = StartupQuestOverlayDismissPolicy.allowedDispatchAction(action) &&
                startupQuestOverlayDispatchScope.get() == true,
            freshDeckSelectionStartReady = freshDeckSelectionStartReady,
            freshDeckSelectionSelectReady = freshDeckSelectionSelectReady,
            selectedModeStartPermitValid = selectedModeStartPermitValid,
            betaManualTestDeckSelectionPermitValid = manualDeckSelectionPermitValid,
            betaScheduledDeckSelectionPermitValid = scheduledDeckSelectionPermitValid,
            startupDeckSelectionModeNavigationReady = startupDeckSelectionModeNavigationReady,
            seasonRankAwardContinuePermitValid = seasonRankAwardContinuePermitValid,
            seasonRankAwardChestOpenPermitValid = seasonRankAwardChestOpenPermitValid,
            seasonRankAwardRewardsContinuePermitValid = seasonRankAwardRewardsContinuePermitValid,
        )
        if (!startupGateAllowed) {
            log.warn {
                "ACTION_BLOCKED action=$action reason=startup-screen-not-confirmed " +
                    "currentSessionReady=$currentSessionReady freshOnlineMenuReady=$freshOnlineMenuReady " +
                    "freshDeckSelectionStartReady=$freshDeckSelectionStartReady " +
                    "freshDeckSelectionSelectReady=$freshDeckSelectionSelectReady " +
                    "selectedModeStartPermitValid=$selectedModeStartPermitValid " +
                    "modeNavigationPermitValid=$startupDeckSelectionModeNavigationReady " +
                    "dispatch=false"
            }
            return false
        }
        val allowed = allowForState(
            action = action,
            paused = paused,
            working = working,
            mandatoryRankSurrenderPending = mandatoryRankSurrenderPending,
            recoveryCapabilityValid = MandatoryRankSurrenderGuard.isRecoveryCapabilityValid(recoveryCapability),
            terminalCleanupCapabilityValid =
                MandatoryRankSurrenderGuard.isTerminalCleanupCapabilityValid(terminalCleanupCapability),
            terminalCleanupPending = MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
            rankBarrierState = MulliganRankDispatchBarrier.currentState(),
            rankSurrenderRequestCapabilityValid = action == "surrender.request" &&
                MulliganRankDispatchBarrier.isSurrenderCapabilityValid(rankSurrenderCapability),
            startupNoticeDismissPermitValid = action == StartupNoticeRecoveryPolicy.DISPATCH_ACTION &&
                processId != null && gameWindow != null &&
                StartupInputReadiness.hasNoticeDismissPermit(
                    processId,
                    gameWindow.toString(),
                    System.currentTimeMillis(),
                ),
            betaResultConfirmationPermitValid = action == BetaStartupResultConfirmationPolicy.DISPATCH_ACTION &&
                processId != null && gameWindow != null &&
                StartupInputReadiness.hasBetaResultConfirmationPermit(
                    processId,
                    gameWindow.toString(),
                    System.currentTimeMillis(),
                ),
            startupQuestOverlayDismissPermitValid = StartupQuestOverlayDismissPolicy.allowedDispatchAction(action) &&
                startupQuestOverlayDispatchScope.get() == true,
            freshDeckSelectionStartReady = freshDeckSelectionStartReady,
            freshDeckSelectionSelectReady = freshDeckSelectionSelectReady,
            betaManualTestDeckSelectionPermitValid = manualDeckSelectionPermitValid,
            betaScheduledDeckSelectionPermitValid = scheduledDeckSelectionPermitValid,
            startupDeckSelectionModeNavigationPermitValid = startupDeckSelectionModeNavigationReady,
            seasonRankAwardContinuePermitValid = seasonRankAwardContinuePermitValid,
            seasonRankAwardChestOpenPermitValid = seasonRankAwardChestOpenPermitValid,
            seasonRankAwardRewardsContinuePermitValid = seasonRankAwardRewardsContinuePermitValid,
        )
        if (!allowed) return false
        if (action == "startup.handoff" && missingGameRecoveryHandoffCapability.get() != null) {
            val onHandoffAccepted = consumeMissingGameRecoveryHandoffCapability(action)
            if (onHandoffAccepted == null) {
                log.warn {
                    "ACTION_BLOCKED action=startup.handoff reason=missing-game-handoff-capability-consumed dispatch=false"
                }
                return false
            }
            val callbackAccepted = runCatching { onHandoffAccepted() }.onFailure { error ->
                log.error(error) {
                    "ACTION_DISPATCH_CALLBACK_FAILED action=startup.handoff " +
                        "reason=missing-game-recovery-accounting dispatch=false"
                }
            }.getOrDefault(false)
            if (!callbackAccepted) {
                missingGameRecoveryHandoffCapability.set(null)
                log.warn {
                    "ACTION_BLOCKED action=startup.handoff " +
                        "reason=missing-game-recovery-accounting-rejected dispatch=false"
                }
                return false
            }
            log.info {
                "ACTION_DISPATCH_HANDOFF_GATE_ACCEPTED action=startup.handoff source=missing-game " +
                    "acceptance=final-gate-before-transport"
            }
        }
        if (action == "startup.handoff" && idleWatchdogRestartHandoffCapability.get() != null) {
            val onHandoffAccepted = consumeIdleWatchdogRestartHandoffCapability(action)
            if (onHandoffAccepted == null) {
                log.warn {
                    "ACTION_BLOCKED action=startup.handoff reason=idle-watchdog-handoff-capability-consumed dispatch=false"
                }
                return false
            }
            runCatching { onHandoffAccepted() }.onFailure { error ->
                log.error(error) {
                    "ACTION_DISPATCH_CALLBACK_FAILED action=startup.handoff " +
                        "reason=idle-watchdog-restart-accounting dispatch=false"
                }
                return false
            }
        }
        if (action == "surrender.request" && rankSurrenderCapability != null &&
            !MulliganRankDispatchBarrier.consumeSurrenderCapability(rankSurrenderCapability)
        ) {
            log.warn {
                "ACTION_BLOCKED action=$action reason=rank-surrender-capability-consumed dispatch=false"
            }
            return false
        }
        return true
    }

    internal fun startupQuestOverlayPermitValid(
        permit: StartupQuestOverlayDismissPermitStore.Permit?,
        pid: Long?,
        window: String?,
        point: java.awt.Point,
        nowMs: Long,
        consume: Boolean,
        action: String = StartupQuestOverlayDismissPolicy.DISPATCH_ACTION,
    ): Boolean {
        val valid = if (consume) {
            StartupQuestOverlayDismissAuthorization.permits.consume(permit, pid, window, point, nowMs)
        } else {
            StartupQuestOverlayDismissAuthorization.permits.isValid(permit, pid, window, point, nowMs)
        }
        if (!valid) {
            log.warn {
                "ACTION_BLOCKED action=$action " +
                    "reason=no-valid-one-use-permit pid=${pid ?: "none"} window=${window ?: "none"} " +
                    "point=(${point.x},${point.y}) dispatch=false"
            }
        }
        return valid
    }

    internal fun dispatchStartupQuestOverlayDismiss(
        permit: StartupQuestOverlayDismissPermitStore.Permit?,
        pid: Long?,
        window: String?,
        point: java.awt.Point,
        nowMs: Long,
        action: String = StartupQuestOverlayDismissPolicy.DISPATCH_ACTION,
        dispatch: () -> Boolean,
    ): Boolean {
        if (!StartupQuestOverlayRecoveryFence.isActive() ||
            !StartupQuestOverlayDismissPolicy.allowedDispatchAction(action) ||
            !startupQuestOverlayPermitValid(permit, pid, window, point, nowMs, consume = true, action = action)
        ) return false
        startupQuestOverlayDispatchScope.set(true)
        return try {
            dispatch()
        } finally {
            startupQuestOverlayDispatchScope.remove()
        }
    }

    internal fun reconcileStartupMissingGameTerminalCleanupFence(
        gameAlive: Boolean,
        acceptedCleanupProof: Boolean,
    ): Boolean {
        if (gameAlive || !acceptedCleanupProof) return false
        return reconcileMissingGameTerminalCleanupFence(
            gameAlive = false,
            activeGame = false,
            activeMatchmaking = false,
            authoritativeTerminalProof = true,
        )
    }

    internal fun reconcileMissingGameTerminalCleanupFence(
        gameAlive: Boolean,
        activeGame: Boolean,
        activeMatchmaking: Boolean,
        authoritativeTerminalProof: Boolean,
    ): Boolean {
        val acceptedCleanupProof = !MandatoryRankSurrenderGuard.isPending() &&
            MandatoryRankSurrenderGuard.isTerminalCleanupPending()
        if (!LiveMissingGameRecoveryPolicy.shouldReleaseTerminalCleanupFence(
                terminalCleanupPending = MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
                gameAlive = gameAlive,
                activeGame = activeGame && gameAlive,
                activeMatchmaking = activeMatchmaking && gameAlive,
                authoritativeTerminalProof = authoritativeTerminalProof || (!gameAlive && acceptedCleanupProof),
            )
        ) return false
        return MandatoryRankSurrenderGuard.reconcileMissingProcessAfterTerminalProof(
            completeCurrentGameTerminalProof = true,
            gameProcessAlive = false,
        )
    }

    internal fun allowForState(
        action: String,
        paused: Boolean,
        working: Boolean,
        mandatoryRankSurrenderPending: Boolean = false,
        recoveryCapabilityValid: Boolean = false,
        terminalCleanupCapabilityValid: Boolean = false,
        terminalCleanupPending: Boolean = false,
        rankBarrierState: MulliganRankDispatchBarrier.State = MulliganRankDispatchBarrier.State.IDLE,
        rankSurrenderRequestCapabilityValid: Boolean = false,
        currentSessionReady: Boolean = true,
        freshOnlineMenuReady: Boolean = false,
        preSessionReconnectPermitValid: Boolean = false,
        startupTraditionalBattleSelectionReady: Boolean = false,
        startupNoticeDismissPermitValid: Boolean = false,
        betaResultConfirmationPermitValid: Boolean = false,
        startupQuestOverlayDismissPermitValid: Boolean = false,
        freshDeckSelectionStartReady: Boolean = false,
        freshDeckSelectionSelectReady: Boolean = false,
        selectedModeStartPermitValid: Boolean = false,
        betaManualTestDeckSelectionPermitValid: Boolean = false,
        betaScheduledDeckSelectionPermitValid: Boolean = false,
        startupDeckSelectionModeNavigationPermitValid: Boolean = false,
        seasonRankAwardContinuePermitValid: Boolean = false,
        seasonRankAwardChestOpenPermitValid: Boolean = false,
        seasonRankAwardRewardsContinuePermitValid: Boolean = false,
    ): Boolean {
        if (paused || !working) {
            log.warn {
                "ACTION_BLOCKED action=$action reason=${if (paused) "paused" else "not-working"} " +
                    "pause=$paused working=$working dispatch=false"
            }
            return false
        }
        if (!StartupInputAuthorizationPolicy.allows(
                action = action,
                currentSessionReady = currentSessionReady,
                freshOnlineMenuReady = freshOnlineMenuReady,
                reconnectPermitValid = preSessionReconnectPermitValid,
                terminalCleanupCapabilityValid = terminalCleanupCapabilityValid,
                rankSurrenderCapabilityValid = rankSurrenderRequestCapabilityValid,
                startupTraditionalBattleSelectionReady = startupTraditionalBattleSelectionReady,
                startupNoticeDismissPermitValid = startupNoticeDismissPermitValid,
                betaResultConfirmationPermitValid = betaResultConfirmationPermitValid,
                startupQuestOverlayDismissPermitValid = startupQuestOverlayDismissPermitValid,
                freshDeckSelectionStartReady = freshDeckSelectionStartReady,
                freshDeckSelectionSelectReady = freshDeckSelectionSelectReady,
                selectedModeStartPermitValid = selectedModeStartPermitValid,
                betaManualTestDeckSelectionPermitValid = betaManualTestDeckSelectionPermitValid,
                betaScheduledDeckSelectionPermitValid = betaScheduledDeckSelectionPermitValid,
                startupDeckSelectionModeNavigationReady = startupDeckSelectionModeNavigationPermitValid,
                seasonRankAwardContinuePermitValid = seasonRankAwardContinuePermitValid,
                seasonRankAwardChestOpenPermitValid = seasonRankAwardChestOpenPermitValid,
                seasonRankAwardRewardsContinuePermitValid = seasonRankAwardRewardsContinuePermitValid,
            )
        ) {
            log.warn {
                "ACTION_BLOCKED action=$action reason=startup-screen-not-confirmed " +
                    "currentSessionReady=$currentSessionReady freshOnlineMenuReady=$freshOnlineMenuReady " +
                    "freshDeckSelectionStartReady=$freshDeckSelectionStartReady " +
                    "freshDeckSelectionSelectReady=$freshDeckSelectionSelectReady " +
                    "selectedModeStartPermitValid=$selectedModeStartPermitValid " +
                    "dispatch=false"
            }
            return false
        }
        val terminalCleanupAllowed = action == "terminal-result.dismiss" && terminalCleanupCapabilityValid
        if (terminalCleanupPending && !terminalCleanupAllowed) {
            terminalCleanupBlockLogThrottle.onBlocked(action)?.let { suppressed ->
                log.warn {
                    "ACTION_BLOCKED action=$action reason=terminal-result-cleanup-pending " +
                        "pause=false working=true dispatch=false" +
                        if (suppressed > 0) " repeatedSuppressed=$suppressed" else ""
                }
            }
            return false
        }
        terminalCleanupBlockLogThrottle.onAllowed(action)
        val rankPolicyApplies = !isRankIndependentAction(action)
        val rankSurrenderRecoveryAllowed = rankBarrierState == MulliganRankDispatchBarrier.State.SURRENDER_REQUIRED &&
            recoveryCapabilityValid
        val rankSurrenderRequestAllowed = rankBarrierState == MulliganRankDispatchBarrier.State.SURRENDER_REQUIRED &&
            action == "surrender.request" && rankSurrenderRequestCapabilityValid
        if (rankPolicyApplies && (rankBarrierState == MulliganRankDispatchBarrier.State.PENDING ||
            rankBarrierState == MulliganRankDispatchBarrier.State.SURRENDER_REQUIRED &&
            !rankSurrenderRecoveryAllowed && !rankSurrenderRequestAllowed && !terminalCleanupAllowed)
        ) {
            log.warn {
                "ACTION_BLOCKED action=$action reason=mulligan-rank-preflight-${rankBarrierState.name.lowercase()} " +
                    "pause=false working=true dispatch=false"
            }
            return false
        }
        if (rankPolicyApplies && mandatoryRankSurrenderPending && !recoveryCapabilityValid &&
            !rankSurrenderRequestAllowed && !terminalCleanupAllowed
        ) {
            log.warn {
                "ACTION_BLOCKED action=$action reason=mandatory-rank-surrender-pending " +
                    "pause=false working=true dispatch=false"
            }
            return false
        }
        return true
    }

    /** Rank authorization is a gameplay gate; it never controls startup or queue dispatch. */
    private fun isRankIndependentAction(action: String): Boolean =
        action.startsWith("startup.") ||
            (!BetaManualTestDeckSelectionPermit.isSelectionAction(action) &&
                !BetaScheduledDeckSelectionPermit.isSelectionAction(action) && action.startsWith("matchmaking.")) ||
            action.startsWith("queue.") ||
            action == "recovery.reconnect" ||
            action == StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION ||
            action in SEASON_RANK_AWARD_ACTIONS

    private fun seasonRankAwardContinuePermitValid(
        action: String,
        processId: Int?,
        gameWindow: com.sun.jna.platform.win32.WinDef.HWND?,
        exactWindowVerified: Boolean,
        currentSessionReady: Boolean,
        paused: Boolean,
        working: Boolean,
    ): Boolean = action == SeasonRankAwardRecoveryPolicy.DISPATCH_ACTION &&
        isSeasonRankAwardContinueDispatchScoped() && processId != null && processId > 0 && gameWindow != null &&
        exactWindowVerified && SeasonRankAwardRecoveryPolicy.allowsMenuContext(
            seasonRankAwardDispatchMode(), currentSessionReady,
        ) && !WarEx.inWar && Mode.currMode != ModeEnum.GAMEPLAY && Mode.nextMode != ModeEnum.GAMEPLAY &&
        !GameUtil.isTerminalGameState() &&
        !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
        !LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() &&
        !MandatoryRankSurrenderGuard.isPending() && !MandatoryRankSurrenderGuard.isTerminalCleanupPending() &&
        !paused && working

    private fun seasonRankAwardChestOpenPermitValid(
        action: String,
        processId: Int?,
        gameWindow: com.sun.jna.platform.win32.WinDef.HWND?,
        exactWindowVerified: Boolean,
        currentSessionReady: Boolean,
        paused: Boolean,
        working: Boolean,
    ): Boolean = action == SeasonRankAwardRecoveryPolicy.OPEN_CHEST_ACTION &&
        isSeasonRankAwardChestOpenDispatchScoped() && processId != null && processId > 0 && gameWindow != null &&
        exactWindowVerified && SeasonRankAwardRecoveryPolicy.allowsMenuContext(
            seasonRankAwardDispatchMode(), currentSessionReady,
        ) && !WarEx.inWar && Mode.currMode != ModeEnum.GAMEPLAY && Mode.nextMode != ModeEnum.GAMEPLAY &&
        !GameUtil.isTerminalGameState() && !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
        !LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() && !MandatoryRankSurrenderGuard.isPending() &&
        !MandatoryRankSurrenderGuard.isTerminalCleanupPending() && !paused && working

    private fun seasonRankAwardRewardsContinuePermitValid(
        action: String,
        processId: Int?,
        gameWindow: com.sun.jna.platform.win32.WinDef.HWND?,
        exactWindowVerified: Boolean,
        currentSessionReady: Boolean,
        paused: Boolean,
        working: Boolean,
    ): Boolean = action == SeasonRankAwardRecoveryPolicy.REWARDS_CONTINUE_ACTION &&
        isSeasonRankAwardRewardsContinueDispatchScoped() && processId != null && processId > 0 && gameWindow != null &&
        exactWindowVerified && SeasonRankAwardRecoveryPolicy.allowsMenuContext(
            seasonRankAwardDispatchMode(), currentSessionReady,
        ) && !WarEx.inWar && Mode.currMode != ModeEnum.GAMEPLAY && Mode.nextMode != ModeEnum.GAMEPLAY &&
        !GameUtil.isTerminalGameState() && !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
        !LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() && !MandatoryRankSurrenderGuard.isPending() &&
        !MandatoryRankSurrenderGuard.isTerminalCleanupPending() && !paused && working

    internal fun allowedForState(paused: Boolean, working: Boolean): Boolean = !paused && working
}
