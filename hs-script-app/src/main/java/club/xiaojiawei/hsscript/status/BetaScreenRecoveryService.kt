package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.config.StarterConfig
import club.xiaojiawei.hsscript.core.Core
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.listener.log.PowerLogListener
import club.xiaojiawei.hsscript.ocr.OcrProviderKind
import club.xiaojiawei.hsscript.ocr.OcrRuntime
import club.xiaojiawei.hsscript.starter.GameStartupHandoffPolicy
import club.xiaojiawei.hsscript.starter.GameStartupRecoveryPolicy
import club.xiaojiawei.hsscript.strategy.AbstractModeStrategy
import club.xiaojiawei.hsscript.strategy.AbstractPhaseStrategy
import club.xiaojiawei.hsscript.status.ScriptStatus
import club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.utils.SystemUtil
import club.xiaojiawei.hsscript.consts.LOG_PATH
import club.xiaojiawei.hsscript.consts.GAME_WAR_LOG_NAME
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.config.EXTRA_THREAD_POOL
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.util.DiagnosticLogChannelPolicy
import club.xiaojiawei.hsscriptbase.util.DiagnosticLogRateLimiter
import club.xiaojiawei.hsscriptbase.enums.ModeEnum
import club.xiaojiawei.hsscriptbase.enums.WarPhaseEnum
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Future
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.io.File
import java.nio.file.Path
import java.time.Instant

/**
 * Beta recovery orchestration. The upstream lifecycle loop remains the owner
 * of normal screen classification; Beta adds paced process recovery, exact
 * native crash-dialog detection, and the opt-in no-progress/foreground path.
 */
internal object BetaScreenRecoveryService {
    private const val STARTUP_RECOVERY_GRACE_MS = 3_000L
    private const val STARTUP_HANDSHAKE_TIMEOUT_MS = 60_000L
    private const val STARTUP_FAILURE_MONITOR_INTERVAL_MS = 10_000L
    /**
     * Exact Beta gets a mandatory current-session Power.log watchdog.  The
     * existing optional monitor remains the RC/legacy path; Beta must not
     * depend on ScreenRecoveryRuntime's opt-in generation for this safety net.
     */
    private val betaNoProgressWatchdog = NoProgressWatchdog(
        noProgressTimeoutMs = 120_000L,
        recoverExpectedLivePhases = true,
        recoverVerifiedTerminalNoProgress = true,
        resetOnLineageChange = true,
        restartImmediatelyOnNoProgressTimeout = true,
        recoverUnconfirmedCurrentSessionNoProgress = true,
        recoverMenuOrMatchingNoProgress = true,
        recoverUnboundCurrentSessionNoProgress = true,
    )
    /** RC and non-Beta channels retain the legacy optional watchdog policy. */
    private val legacyNoProgressWatchdog = NoProgressWatchdog()
    private val candidateScreenWatchdog = BetaCandidateScreenWatchdog()
    private val noProgressLogRateLimiter = DiagnosticLogRateLimiter(intervalMs = 60_000L)
    private val startupHandoffActivity = StartupHandoffActivityTracker()
    private val startupFailurePolicy = BetaStartupFailureRecoveryPolicy()
    private val missingGameRecoveryDispatchInFlight = AtomicBoolean(false)
    private val powerLogNoProgressRestartInFlight = AtomicBoolean(false)
    /**
     * The startup monitor is scheduled on EXTRA_THREAD_POOL, which also runs
     * OCR and screen-recovery work.  Keep the async final-gate/force-restart
     * continuation on a separate daemon lane so a busy capture queue cannot
     * hold the one-use dispatch flag for minutes after the policy has fired.
     */
    private val missingGameRecoveryExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "BetaMissingGameRecovery").apply { isDaemon = true }
        }
    }
    /**
     * The Beta startup-failure observer must not wait behind screen/OCR work.
     * Its 10-second tick is the clock that starts the missing-client grace
     * decision; sharing EXTRA_THREAD_POOL can defer that clock for minutes
     * when the capture queue is saturated. Release Candidate intentionally
     * keeps the pre-existing shared-pool scheduling below.
     */
    private val betaStartupFailureMonitorExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "BetaStartupRecoveryMonitor").apply { isDaemon = true }
        }
    }
    /** A handoff deadline must survive a blocked synchronous observation tick. */
    private val betaMissingGameRecoveryDeadlineExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "BetaMissingGameRecoveryDeadline").apply { isDaemon = true }
        }
    }
    private val betaPowerLogNoProgressMonitorExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "BetaPowerLogNoProgressMonitor").apply { isDaemon = true }
        }
    }
    private val betaMissingGameRecoveryDeadline: BetaMissingGameRecoveryDeadline by lazy {
        BetaMissingGameRecoveryDeadline(
            scheduler = betaMissingGameRecoveryDeadlineExecutor,
            onFailure = { error ->
                log.error(error) {
                    "BETA_MISSING_GAME_RECOVERY_DEADLINE_FAILED watchdog=RETAINED"
                }
            },
        )
    }
    private val recoveryCascadeGuard = RecoveryCascadeGuard()
    private val foregroundFailureCount = AtomicInteger(0)
    private val foregroundRecoveryPending = AtomicBoolean(false)
    @Volatile private var noProgressBoundPid: Long? = null
    @Volatile private var noProgressBoundPowerLogPath: String? = null
    @Volatile private var lifecycleStarted = false
    @Volatile private var monitor: ScheduledFuture<*>? = null
    @Volatile private var candidateScreenMonitor: ScheduledFuture<*>? = null
    @Volatile private var startupFailureMonitor: ScheduledFuture<*>? = null
    @Volatile private var powerLogNoProgressMonitor: ScheduledFuture<*>? = null
    @Volatile private var startupFailureSinceMs = 0L
    @Volatile private var lastObservedGamePid: Long? = null
    private val startupFailureDispatchInFlight = AtomicBoolean(false)
    private val startupFailureGeneration = AtomicLong(0L)
    private val candidateRestartGeneration = AtomicLong(0L)
    @Volatile private var startupRecoveryGraceUntil = 0L
    private val startupRecoveryScheduled = AtomicBoolean(false)
    private val missingGameRecoveryAccountingLock = Any()
    @Volatile private var missingGameRecoveryState = LiveMissingGameRecoveryPolicy.State()
    @Volatile private var missingGameExhaustionNotified = false
    @Volatile private var lastCandidateAuthorizedObservation: ScreenStateRecovery.FreshScreenObservation? = null
    @Volatile private var lastCandidateAuthorizedObservationAtMs: Long = 0L

    fun scheduleStartupHandoffWatchdog(
        startupHandshakeConfirmed: () -> Boolean,
        nextFailureAttempt: () -> Int,
        clearFailureAttempts: () -> Unit,
        lastGameLaunchAt: () -> Long,
        retryStarterChain: () -> Unit,
    ) {
        val recoveryToken = ScreenRecoveryRuntime.tokenOrNull() ?: return
        if (!startupRecoveryScheduled.compareAndSet(false, true)) return
        val taskRef = AtomicReference<Future<*>?>()
        val task = EXTRA_THREAD_POOL.submit {
            try {
                while (ScreenRecoveryRuntime.isCurrent(recoveryToken)) {
                    val observationStartedAt = System.currentTimeMillis()
                    while (ScreenRecoveryRuntime.isCurrent(recoveryToken) &&
                        System.currentTimeMillis() - observationStartedAt < STARTUP_HANDSHAKE_TIMEOUT_MS
                    ) {
                        if (startupHandshakeConfirmed()) {
                            clearFailureAttempts()
                            return@submit
                        }
                        if (!GameUtil.isAliveOfGame()) {
                            val attempt = nextFailureAttempt()
                            val launchAt = lastGameLaunchAt()
                            val now = System.currentTimeMillis()
                            val decision = GameStartupRecoveryPolicy.decide(
                                gameAlive = false,
                                startupConfirmed = false,
                                now = now,
                                lastLaunchAt = launchAt,
                            )
                            log.warn {
                                "GAME_STARTUP_PROCESS_EXITED attempt=$attempt decision=$decision " +
                                    "platformAlive=${GameUtil.isAliveOfPlatform()} " +
                                    "powerLog=${PowerLogListener.logFile?.path() ?: "none"} " +
                                    "powerLogLength=${PowerLogListener.logFile?.length() ?: 0L}"
                            }
                            val retryDelay = GameStartupRecoveryPolicy.retryDelayMs(now, launchAt, attempt)
                            log.info {
                                "GAME_STARTUP_RETRY_DELAY delayMs=$retryDelay attempt=$attempt " +
                                    "strategy=exponential-capped"
                            }
                            Thread.sleep(retryDelay)
                            if (ScreenRecoveryRuntime.isCurrent(recoveryToken) && !startupHandshakeConfirmed()) {
                                log.warn {
                                    "GAME_STARTUP_RETRY action=STARTER_CHAIN reason=process-exited-before-handshake " +
                                        "platformPreserved=true attempt=$attempt retryDelayMs=$retryDelay"
                                }
                                retryStarterChain()
                            }
                            return@submit
                        }
                        Thread.sleep(1_000L)
                    }
                    if (!ScreenRecoveryRuntime.isCurrent(recoveryToken)) return@submit
                    if (startupHandshakeConfirmed()) {
                        clearFailureAttempts()
                        return@submit
                    }
                    val timeoutDecision = GameStartupHandoffPolicy.onHandshakeTimeout(startupConfirmed = false)
                    val recheckDelay = GameStartupHandoffPolicy.handshakeTimeoutRecheckDelayMs()
                    log.warn {
                        "GAME_STARTUP_HANDOFF_UNCONFIRMED action=$timeoutDecision " +
                            "reason=handshake-timeout timeoutMs=$STARTUP_HANDSHAKE_TIMEOUT_MS " +
                            "retryDelayMs=$recheckDelay gameAlive=${GameUtil.isAliveOfGame()} " +
                            "powerLog=${PowerLogListener.logFile?.path() ?: "none"} " +
                            "powerLogLength=${PowerLogListener.logFile?.length() ?: 0L} " +
                            "betaContinues=true pause=${PauseStatus.isPause}"
                    }
                    Thread.sleep(recheckDelay)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                if (ScreenRecoveryRuntime.isCurrent(recoveryToken)) {
                    log.info { "GAME_STARTUP_HANDOFF_WATCHDOG_INTERRUPTED" }
                }
            } finally {
                startupRecoveryScheduled.set(false)
                taskRef.get()?.let(ScreenRecoveryRuntime::forget)
            }
        }
        taskRef.set(task)
        ScreenRecoveryRuntime.track(recoveryToken, task)
    }

    fun initialize() {
        ScreenRecoveryRuntime.initialize()
    }

    fun start() {
        initialize()
        if (!lifecycleStarted) startupFailureGeneration.incrementAndGet()
        lifecycleStarted = true
        startOptionalMonitor()
        startCandidateScreenMonitor()
        startStartupFailureMonitor()
        startPowerLogNoProgressMonitor()
    }

    fun stop() {
        lifecycleStarted = false
        startupFailureGeneration.incrementAndGet()
        monitor?.cancel(true)
        monitor?.let(ScreenRecoveryRuntime::forget)
        monitor = null
        candidateScreenMonitor?.cancel(true)
        candidateScreenMonitor = null
        candidateScreenWatchdog.reset()
        startupFailureMonitor?.cancel(true)
        startupFailureMonitor?.let(ScreenRecoveryRuntime::forget)
        startupFailureMonitor = null
        powerLogNoProgressMonitor?.cancel(true)
        powerLogNoProgressMonitor = null
        betaNoProgressWatchdog.reset()
        legacyNoProgressWatchdog.reset()
        noProgressBoundPid = null
        noProgressBoundPowerLogPath = null
        betaMissingGameRecoveryDeadline.cancel()
        startupFailurePolicy.reset()
        startupFailureSinceMs = 0L
        lastObservedGamePid = null
        missingGameRecoveryState = LiveMissingGameRecoveryPolicy.State()
        missingGameExhaustionNotified = false
        lastCandidateAuthorizedObservation = null
        lastCandidateAuthorizedObservationAtMs = 0L
    }

    internal fun onFeatureChanged(enabled: Boolean) {
        if (!enabled) {
            monitor?.cancel(true)
            monitor?.let(ScreenRecoveryRuntime::forget)
            monitor = null
            if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta") {
                // The mandatory Beta watchdog is independent of this toggle;
                // disabling optional screen extensions must not erase its
                // current-session Power.log baseline.
                foregroundFailureCount.set(0)
                foregroundRecoveryPending.set(false)
                return
            }
            legacyNoProgressWatchdog.reset()
            noProgressBoundPid = null
            noProgressBoundPowerLogPath = null
            foregroundFailureCount.set(0)
            foregroundRecoveryPending.set(false)
        } else if (lifecycleStarted) {
            startOptionalMonitor()
        }
    }

    private fun startOptionalMonitor() {
        // Exact Beta uses the mandatory monitor below.  RC keeps the legacy
        // opt-in ScreenRecoveryRuntime path and its existing semantics.
        if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta") return
        if (!lifecycleStarted || monitor?.isDone == false) return
        val token = ScreenRecoveryRuntime.tokenOrNull() ?: return
        val task = EXTRA_THREAD_POOL.scheduleWithFixedDelay({
            if (ScreenRecoveryRuntime.isCurrent(token)) {
                runRetainedMonitorProbe("BETA_OPTIONAL_RECOVERY_OBSERVATION") {
                    detectNoProgress(token)
                }
            }
        }, 10, 10, TimeUnit.SECONDS)
        if (ScreenRecoveryRuntime.track(token, task)) monitor = task
    }

    /** Exact-Beta current-session Power.log watchdog; independent of the optional feature gate. */
    private fun startPowerLogNoProgressMonitor() {
        if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) != "beta" ||
            !lifecycleStarted || powerLogNoProgressMonitor?.isDone == false
        ) return
        val task = betaPowerLogNoProgressMonitorExecutor.scheduleWithFixedDelay({
            if (lifecycleStarted && BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta") {
                runRetainedMonitorProbe("BETA_POWER_LOG_RECOVERY_OBSERVATION") {
                    detectNoProgress(null)
                }
            }
        }, STARTUP_FAILURE_MONITOR_INTERVAL_MS, STARTUP_FAILURE_MONITOR_INTERVAL_MS, TimeUnit.MILLISECONDS)
        powerLogNoProgressMonitor = task
        log.info {
            "BETA_POWER_LOG_NO_PROGRESS_MONITOR_STARTED intervalMs=$STARTUP_FAILURE_MONITOR_INTERVAL_MS " +
                "thresholdMs=120000 optionalExtensionsEnabled=${ScreenRecoveryRuntime.isEnabled()}"
        }
    }

    /** Keep fixed-delay monitor tasks alive when a read-only observation faults. */
    private fun runRetainedMonitorProbe(
        operation: String,
        probe: () -> Unit,
    ) {
        val startedAtNanos = System.nanoTime()
        try {
            probe()
        } catch (error: Throwable) {
            log.error(error) { "${operation}_FAILED watchdog=RETAINED" }
        } finally {
            val durationMs = TimeUnit.NANOSECONDS.toMillis(
                (System.nanoTime() - startedAtNanos).coerceAtLeast(0L),
            )
            if (durationMs >= STARTUP_FAILURE_MONITOR_INTERVAL_MS) {
                log.warn {
                    "${operation}_SLOW durationMs=$durationMs " +
                        "intervalMs=$STARTUP_FAILURE_MONITOR_INTERVAL_MS watchdog=RETAINED"
                }
            }
        }
    }

    /** Test seam for the fixed-delay exception-retention contract. */
    internal fun runRetainedMonitorProbeForTest(probe: () -> Unit) =
        runRetainedMonitorProbe("BETA_TEST_MONITOR_OBSERVATION", probe)

    /** Beta-only fresh-capture monitor for a repeated blocked candidate screen. */
    private fun startCandidateScreenMonitor() {
        if (!lifecycleStarted || !BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL) ||
            candidateScreenMonitor?.isDone == false
        ) return
        val task = EXTRA_THREAD_POOL.scheduleWithFixedDelay({
            if (lifecycleStarted && BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL)) {
                runCatching { detectCandidateScreen() }
                    .onFailure { error ->
                        log.error(error) { "BETA_CANDIDATE_SCREEN_OBSERVATION_FAILED watchdog=RETAINED" }
                    }
            }
        }, 10, 10, TimeUnit.SECONDS)
        candidateScreenMonitor = task
        log.info { "BETA_CANDIDATE_SCREEN_MONITOR_STARTED intervalMs=10000 thresholdMs=${BetaCandidateScreenWatchdog.DEFAULT_STABLE_THRESHOLD_MS}" }
    }

    internal fun candidateScreenMonitorScheduledForTest(): Boolean =
        candidateScreenMonitor?.let { !it.isDone && !it.isCancelled } == true

    internal fun resetCandidateObservationForTest() {
        lastCandidateAuthorizedObservation = null
        lastCandidateAuthorizedObservationAtMs = 0L
    }

    private fun detectCandidateScreen() {
        val now = System.currentTimeMillis()
        val rawObservation = if (
            WorkTimeListener.working && !PauseStatus.isPause && !PowerLogListener.replayingExistingLog
        ) {
            runCatching { ScreenStateRecovery.observeFreshScreenForBetaCandidateWatchdog() }
                .onFailure { error ->
                    log.warn(error) { "BETA_CANDIDATE_SCREEN_CAPTURE_FAILED action=WAIT_UNCERTAIN" }
                }
                .getOrNull()
        } else null
        val observation = rawObservation?.let { reconcileFreshCandidateObservation(it, now) }
        if (observation != null) {
            val savedProgressRecovery = observation.isSavedProgressRecoveryCandidate(
                PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence(),
            )
            val queueOrGame = (observation.currentSessionReady && !savedProgressRecovery) ||
                observation.screen.equals("MATCHMAKING", ignoreCase = true) ||
                observation.screen.equals("GAMEPLAY", ignoreCase = true) ||
                !observation.noActiveMatchmakingEvidence
            if (queueOrGame) {
                lastCandidateAuthorizedObservation = null
                lastCandidateAuthorizedObservationAtMs = 0L
            } else if (observation.captureIdentityIsUsableForCandidate(
                    PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence(),
                )
            ) {
                lastCandidateAuthorizedObservation = observation
                lastCandidateAuthorizedObservationAtMs = now
            }
        }
        val snapshot = candidateSnapshot(now, observation)
        val decision = candidateScreenWatchdog.observe(snapshot)
        if (decision.action == BetaCandidateScreenWatchdog.Action.DEFER_MANUAL_PAUSE &&
            DiagnosticLogChannelPolicy.betaNoiseReductionEnabled(BuildInfo.RELEASE_CHANNEL)
        ) {
            log.debug {
                "BETA_CANDIDATE_SCREEN_OBSERVATION screen=${snapshot.screen ?: "UNKNOWN"} " +
                    "action=${decision.action} reason=${decision.reason} suppressedByManualPause=true"
            }
        } else if (decision.action != BetaCandidateScreenWatchdog.Action.WAIT &&
            decision.action != BetaCandidateScreenWatchdog.Action.DEFER_HEALTHY_SCREEN
        ) {
            log.warn {
                "BETA_CANDIDATE_SCREEN_OBSERVATION screen=${snapshot.screen ?: "UNKNOWN"} " +
                    "dialog=${snapshot.dialogScreen ?: "none"} confidence=${snapshot.confidence} " +
                    "pid=${snapshot.pid ?: "none"} hwnd=${snapshot.hwnd ?: "none"} " +
                    "foreground=${snapshot.foregroundIdentity ?: "none"} action=${decision.action} " +
                    "reason=${decision.reason} stableForMs=${decision.stableForMs} " +
                    "positiveObservations=${decision.positiveObservations} restartCount=${decision.restartCount}"
            }
        }
        if (decision.action == BetaCandidateScreenWatchdog.Action.EXHAUSTED) {
            log.error {
                "BETA_CANDIDATE_SCREEN_MANUAL_ATTENTION_REQUIRED " +
                    "screen=${snapshot.screen ?: "UNKNOWN"} dialog=${snapshot.dialogScreen ?: "none"} " +
                    "restartCount=${decision.restartCount} action=NO_FURTHER_RESTARTS"
            }
            return
        }
        if (decision.action == BetaCandidateScreenWatchdog.Action.RESTART_STUCK_MATCHMAKING) {
            val queueObservation = observation
            if (queueObservation == null || !candidateMatchmakingRestartStillSafe(
                    queueObservation,
                    queueStableForMs = decision.stableForMs,
                )) {
                log.warn {
                    "BETA_STUCK_MATCHMAKING_RESTART_DEFERRED reason=final-queue-fence " +
                        "pid=${queueObservation?.pid ?: "none"} hwnd=${queueObservation?.hwnd ?: "none"} dispatch=false"
                }
                return
            }
            dispatchStuckMatchmakingRestart(queueObservation, decision)
            return
        }
        if (decision.action != BetaCandidateScreenWatchdog.Action.RESTART) return
        val restartObservation = observation ?: lastCandidateAuthorizedObservation
        if (observation == null && restartObservation != null) {
            log.warn {
                "BETA_CANDIDATE_SCREEN_RESTART_USING_LAST_AUTHORIZED_OBSERVATION " +
                    "screen=${restartObservation.screen} pid=${restartObservation.pid} hwnd=${restartObservation.hwnd} " +
                    "ageMs=${(now - lastCandidateAuthorizedObservationAtMs).coerceAtLeast(0L)} " +
                    "reason=bounded-capture-gap"
            }
        }
        if (!candidateRestartStillSafe(restartObservation)) {
            val restartFenceReason = candidateRestartFenceReason(restartObservation) ?: "runtime-fence-changed"
            candidateScreenWatchdog.reset()
            log.warn {
                "BETA_CANDIDATE_SCREEN_RESTART_DEFERRED reason=$restartFenceReason " +
                    "action=NO_RESTART pid=${restartObservation?.pid ?: "none"} hwnd=${restartObservation?.hwnd ?: "none"}"
            }
            return
        }
        val restartGeneration = candidateRestartGeneration.incrementAndGet()
        val expectedGamePid = restartObservation?.pid
        log.error {
            "BETA_CANDIDATE_SCREEN_RESTART_AUTHORIZED " +
                "screen=${snapshot.screen ?: "UNKNOWN"} dialog=${snapshot.dialogScreen ?: "none"} " +
                "stableForMs=${decision.stableForMs} positiveObservations=${decision.positiveObservations} " +
                "restartCount=${decision.restartCount} restartGeneration=$restartGeneration " +
                "expectedGamePid=${expectedGamePid ?: "none"} action=CORE_IDLE_WATCHDOG_RESTART_NO_INPUT_NO_PAUSE"
        }
        Core.restartFromIdleWatchdog(
            afterClientTerminated = {
                val armed = ActionDispatchGate.armBetaIdleWatchdogRestartHandoff(
                    expectedGamePid = expectedGamePid,
                    restartGeneration = restartGeneration,
                    restartGenerationMatches = {
                        candidateRestartGeneration.get() == restartGeneration
                    },
                    expectedPidStillAbsent = {
                        expectedGamePid != null &&
                            !GameUtil.isAliveOfGame() &&
                            GameUtil.findGameProcessIdForDiagnostics() == null
                    },
                    handoffStillAuthorized = {
                        val guardian = readCurrentGuardianRunState()
                        lifecycleStarted && BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL) &&
                            candidateRestartGeneration.get() == restartGeneration &&
                            WorkTimeListener.working && !PauseStatus.isPause &&
                            !GameUtil.isAliveOfGame() &&
                            !ScreenStateRecovery.isCurrentGameSessionReadyForStart() &&
                            !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
                            !LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() &&
                            !LifecycleTrace.hasRecentMatchmakingInputIntent() &&
                            guardian?.identityMatches == true && guardian.intent == "RUNNING" &&
                            guardian.working && !guardian.paused &&
                            guardian.heartbeatAgeMs in 0..GuardianRunStateReader.MAX_HEARTBEAT_AGE_MS
                    },
                )
                log.info {
                    "BETA_IDLE_WATCHDOG_RESTART_HANDOFF_ARMED armed=$armed " +
                        "restartGeneration=$restartGeneration expectedGamePid=${expectedGamePid ?: "none"} " +
                        "acceptance=actual-startup-handoff-gate"
                }
            },
        )
    }

    /**
     * Deterministic production-dispatch seam.  The live monitor uses the
     * default process/window providers above; tests may supply an exact
     * captured PID/HWND and a restart recorder without touching the desktop.
     */
    internal fun dispatchCandidateRestartForTest(
        decision: BetaCandidateScreenWatchdog.Decision,
        observation: ScreenStateRecovery.FreshScreenObservation?,
        currentPid: Long,
        currentHwnd: String,
        currentWindowVerified: Boolean,
        restartAction: () -> Unit,
        inWarOverride: Boolean = false,
        authoritativeTerminalProofOverride: Boolean? = null,
        pausedOverride: Boolean = false,
        workingOverride: Boolean = true,
    ): Boolean {
        if (decision.action != BetaCandidateScreenWatchdog.Action.RESTART) return false
        if (!candidateRestartStillSafe(
                observation,
                currentPidOverride = currentPid,
                currentHwndOverride = currentHwnd,
                currentWindowVerifiedOverride = currentWindowVerified,
                betaChannelOverride = true,
                workingOverride = workingOverride,
                pausedOverride = pausedOverride,
                inWarOverride = inWarOverride,
                authoritativeTerminalProofOverride = authoritativeTerminalProofOverride,
            )) return false
        restartAction()
        return true
    }

    /** Production final-fence seam for the bounded, pre-session queue restart. */
    internal fun dispatchStuckMatchmakingRestartForTest(
        decision: BetaCandidateScreenWatchdog.Decision,
        observation: ScreenStateRecovery.FreshScreenObservation,
        currentPid: Long,
        currentHwnd: String,
        currentWindowVerified: Boolean,
        gameAlive: Boolean = true,
        currentSessionReady: Boolean = false,
        entryGuard: Boolean = false,
        betaChannel: Boolean = true,
        working: Boolean = true,
        paused: Boolean = false,
        inWar: Boolean = false,
        guardianAuthorized: Boolean = true,
        restartAction: () -> Unit,
    ): Boolean {
        if (decision.action != BetaCandidateScreenWatchdog.Action.RESTART_STUCK_MATCHMAKING) return false
        if (!candidateMatchmakingRestartStillSafe(
                observation = observation,
                currentPidOverride = currentPid,
                currentHwndOverride = currentHwnd,
                currentWindowVerifiedOverride = currentWindowVerified,
                queueStableForMs = decision.stableForMs,
                gameAliveOverride = gameAlive,
                currentSessionReadyOverride = currentSessionReady,
                entryGuardOverride = entryGuard,
                betaChannelOverride = betaChannel,
                workingOverride = working,
                pausedOverride = paused,
                inWarOverride = inWar,
                guardianAuthorizedOverride = guardianAuthorized,
            )
        ) return false
        restartAction()
        return true
    }

    /**
     * Exercises the same verified-close callback boundary used by the live
     * queue restart without starting Core or touching the desktop.  The
     * callback clears only the exact old queue episode, arms the real
     * one-use ActionDispatchGate capability, and crosses the real
     * startup.handoff consumer twice so duplicate acceptance is observable.
     */
    internal fun completeStuckMatchmakingRestartForTest(
        expectedGamePid: Long,
        restartGeneration: Long,
        onHandoffAccepted: () -> Unit = {},
        activeMatchmaking: Boolean = false,
        restartGenerationMatches: Boolean = true,
    ): Triple<Boolean, Boolean, Boolean> {
        LifecycleTrace.clearActiveMatchmakingEvidenceAfterVerifiedProcessClose(
            "stuck-matchmaking-restart-test-close",
        )
        return ActionDispatchGate.withIdleWatchdogRestartHandoffTestRuntime(
            betaChannel = true,
            gameAlive = false,
            paused = false,
            working = true,
            activeMatchmaking = activeMatchmaking,
            currentSessionReady = false,
            guardianAuthorized = true,
            expectedPidStillAbsent = true,
            restartGenerationMatches = restartGenerationMatches,
        ) {
            val armed = onStuckMatchmakingClientTerminated(
                expectedGamePid = expectedGamePid,
                restartGeneration = restartGeneration,
                onHandoffAccepted = onHandoffAccepted,
            )
            val accepted = if (armed) ActionDispatchGate.allow("startup.handoff") else false
            val duplicateAccepted = if (armed) ActionDispatchGate.allow("startup.handoff") else false
            Triple(armed, accepted, duplicateAccepted)
        }
    }

    /** Shared by the real Core callback and the deterministic consumer seam. */
    private fun onStuckMatchmakingClientTerminated(
        expectedGamePid: Long,
        restartGeneration: Long,
        onHandoffAccepted: () -> Unit = {},
    ): Boolean {
        // The exact queue process has been closed. Its old visual and click
        // latches are no longer current and must not block the new
        // startup.handoff capability; a new queue capture will mint fresh
        // evidence after the starter chain returns.
        LifecycleTrace.clearActiveMatchmakingEvidenceAfterVerifiedProcessClose(
            "stuck-matchmaking-restart-core-close",
        )
        val armed = ActionDispatchGate.armBetaIdleWatchdogRestartHandoff(
            expectedGamePid = expectedGamePid,
            restartGeneration = restartGeneration,
            restartGenerationMatches = {
                candidateRestartGeneration.get() == restartGeneration
            },
            expectedPidStillAbsent = {
                !GameUtil.isAliveOfGame() &&
                    GameUtil.findGameProcessIdForDiagnostics() == null
            },
            handoffStillAuthorized = {
                val guardian = readCurrentGuardianRunState()
                lifecycleStarted && BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta" &&
                    candidateRestartGeneration.get() == restartGeneration &&
                    WorkTimeListener.working && !PauseStatus.isPause &&
                    !GameUtil.isAliveOfGame() &&
                    !ScreenStateRecovery.isCurrentGameSessionReadyForStart() &&
                    !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
                    !LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() &&
                    guardian?.identityMatches == true && guardian.intent == "RUNNING" &&
                    guardian.working && !guardian.paused &&
                    guardian.heartbeatAgeMs in 0..GuardianRunStateReader.MAX_HEARTBEAT_AGE_MS
            },
            onHandoffAccepted = onHandoffAccepted,
        )
        log.info {
            "BETA_STUCK_MATCHMAKING_RESTART_HANDOFF_ARMED armed=$armed " +
                "restartGeneration=$restartGeneration expectedGamePid=$expectedGamePid " +
                "acceptance=actual-startup-handoff-gate"
        }
        return armed
    }

    private fun dispatchStuckMatchmakingRestart(
        observation: ScreenStateRecovery.FreshScreenObservation,
        decision: BetaCandidateScreenWatchdog.Decision,
    ) {
        if (!candidateMatchmakingRestartStillSafe(observation, queueStableForMs = decision.stableForMs)) return
        val restartGeneration = candidateRestartGeneration.incrementAndGet()
        val expectedGamePid = observation.pid
        log.error {
            "BETA_STUCK_MATCHMAKING_RESTART_AUTHORIZED " +
                "stableForMs=${decision.stableForMs} positiveObservations=${decision.positiveObservations} " +
                "restartCount=${decision.restartCount} restartGeneration=$restartGeneration " +
                "expectedGamePid=$expectedGamePid action=CORE_IDLE_WATCHDOG_RESTART_NO_INPUT_NO_PAUSE"
        }
        Core.restartFromIdleWatchdog(
            afterClientTerminated = {
                onStuckMatchmakingClientTerminated(expectedGamePid, restartGeneration)
            },
        )
    }

    private fun candidateMatchmakingRestartStillSafe(
        observation: ScreenStateRecovery.FreshScreenObservation,
        queueStableForMs: Long = 0L,
        currentPidOverride: Long? = null,
        currentHwndOverride: String? = null,
        currentWindowVerifiedOverride: Boolean? = null,
        gameAliveOverride: Boolean? = null,
        currentSessionReadyOverride: Boolean? = null,
        entryGuardOverride: Boolean? = null,
        betaChannelOverride: Boolean? = null,
        workingOverride: Boolean? = null,
        pausedOverride: Boolean? = null,
        inWarOverride: Boolean? = null,
        guardianAuthorizedOverride: Boolean? = null,
    ): Boolean {
        val currentPid = currentPidOverride ?: GameUtil.findGameProcessIdForDiagnostics()
        val currentHwnd = currentHwndOverride ?: ScriptStatus.gameHWND?.toString()
        val currentWindowVerified = currentWindowVerifiedOverride ?: runCatching {
            GameUtil.isVerifiedCurrentGameWindow(ScriptStatus.gameHWND, observation.pid)
        }.getOrDefault(false)
        val paused = pausedOverride ?: PauseStatus.isPause
        val working = workingOverride ?: WorkTimeListener.working
        val inWar = inWarOverride ?: WarEx.inWar
        val guardianAuthorized = guardianAuthorizedOverride ?: runCatching {
            val guardian = readCurrentGuardianRunState()
            guardian?.identityMatches == true && guardian.intent == "RUNNING" &&
                guardian.working && !guardian.paused &&
                guardian.heartbeatAgeMs in 0..GuardianRunStateReader.MAX_HEARTBEAT_AGE_MS
        }.getOrDefault(false)
        return BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta" &&
            betaChannelOverride != false && observation.screen.equals("MATCHMAKING", ignoreCase = true) &&
            observation.foregroundConfirmed &&
            observation.pid > 0L && observation.hwnd.isNotBlank() &&
            observation.confidence >= BetaCandidateScreenWatchdog.MIN_POSITIVE_CONFIDENCE &&
            !observation.currentSessionReady &&
            currentSessionReadyOverride != true &&
            (gameAliveOverride ?: runCatching { GameUtil.isAliveOfGame() }.getOrDefault(false)) &&
            !paused && working &&
            !inWar &&
            !PowerLogListener.replayingExistingLog &&
            !PowerLogListener.hasCurrentGameTerminalInputFence() &&
            (!(entryGuardOverride ?: LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()) ||
                queueStableForMs >= BetaCandidateScreenWatchdog.DEFAULT_STABLE_THRESHOLD_MS) &&
            currentPid == observation.pid && currentHwnd == observation.hwnd &&
            currentWindowVerified && guardianAuthorized
    }

    internal fun candidateRestartFenceReasonForDispatchTest(
        observation: ScreenStateRecovery.FreshScreenObservation,
        currentPid: Long,
        currentHwnd: String,
        currentWindowVerified: Boolean,
        authoritativeTerminalProof: Boolean? = null,
    ): String? = candidateRestartFenceReason(
        observation,
        currentPidOverride = currentPid,
        currentHwndOverride = currentHwnd,
        currentWindowVerifiedOverride = currentWindowVerified,
        betaChannelOverride = true,
        workingOverride = true,
        pausedOverride = false,
        inWarOverride = false,
        authoritativeTerminalProofOverride = authoritativeTerminalProof,
    )

    /**
     * Reconcile stale queue latches only after a fresh, structurally authorized
     * pre-session deck-selection frame.  The watchdog is read-only here: a
     * real SEARCHING frame, current session, modal, pause, or unverified frame
     * never clears queue evidence.  This closes the pre-match deadlock where a
     * rejected/expired start intent left the old MATCHMAKING latch in place
     * while the client visibly returned to the exact deck Start screen.
     */
    private fun reconcileFreshCandidateObservation(
        observation: ScreenStateRecovery.FreshScreenObservation,
        now: Long,
    ): ScreenStateRecovery.FreshScreenObservation {
        if (!isFreshAuthorizedDeckSelection(observation)) return observation
        val staleScreenEvidence = LifecycleTrace.hasRecentActiveMatchmakingScreen(now)
        val currentEntryGuard = LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(now)
        val staleInputIntent = LifecycleTrace.hasRecentMatchmakingInputIntent(now)
        if (currentEntryGuard) return observation
        if (!staleScreenEvidence && !staleInputIntent) return observation
        if (staleScreenEvidence) {
            LifecycleTrace.clearActiveMatchmakingScreenOnly("fresh-authorized-deck-selection")
        }
        log.info {
            "BETA_CANDIDATE_SCREEN_QUEUE_EVIDENCE_CLEARED " +
                "reason=fresh-authorized-deck-selection pid=${observation.pid} hwnd=${observation.hwnd} " +
                "previousNoActiveMatchmakingEvidence=${observation.noActiveMatchmakingEvidence} " +
                "staleScreenEvidence=$staleScreenEvidence staleInputIntent=$staleInputIntent " +
                "entryGuard=$currentEntryGuard terminalInputFence=${PowerLogListener.hasCurrentGameTerminalInputFence()}"
        }
        return observation.copy(noActiveMatchmakingEvidence = true)
    }

    private fun isFreshAuthorizedDeckSelection(
        observation: ScreenStateRecovery.FreshScreenObservation,
    ): Boolean = observation.screen.equals("DECK_SELECTION", ignoreCase = true) &&
        observation.evidence in setOf(
            "deck-selection-start-control-visual",
            ResultDeckSelectionStartProofPolicy.FAST_VISUAL_EVIDENCE,
        ) &&
        observation.pid > 0L && observation.hwnd.isNotBlank() &&
        observation.confidence >= 85 &&
        observation.foregroundConfirmed &&
        !observation.currentSessionReady && !observation.modalVisible

    private fun candidateSnapshot(
        now: Long,
        observation: ScreenStateRecovery.FreshScreenObservation?,
        authoritativeTerminalProofOverride: Boolean? = null,
        workingOverride: Boolean? = null,
        pausedOverride: Boolean? = null,
        inWarOverride: Boolean? = null,
    ): BetaCandidateScreenWatchdog.Snapshot {
        val authorizedObservation = lastCandidateAuthorizedObservation
        // Both exact Event Quest visual paths are safe to retain across the
        // bounded capture/focus gap. The promo path is the older close-button
        // classifier; the structural path is what the upstream classifier
        // emits for the live overlay fixture. Do not broaden this to arbitrary
        // EVENT_QUEST_OVERLAY/UNKNOWN labels: the helper below still requires
        // exact evidence, PID/HWND, confidence, foreground, empty-session,
        // and no-queue proof.
        val allowExtendedMissingGrace = authorizedObservation?.isExactEventQuestCandidate() == true
        val maxMissingGap = if (allowExtendedMissingGrace) {
            BetaCandidateScreenWatchdog.EXTENDED_EVENT_QUEST_MISSING_OBSERVATION_GAP_MS
        } else {
            BetaCandidateScreenWatchdog.MAX_MISSING_OBSERVATION_GAP_MS
        }
        val staleObservation = observation == null &&
            authorizedObservation?.let {
                now - lastCandidateAuthorizedObservationAtMs <= maxMissingGap
            } == true
        val effectiveObservation = observation ?: lastCandidateAuthorizedObservation.takeIf { staleObservation }
        // A fresh, foreground-authorized deck Start frame is the explicit
        // reconciliation boundary for stale pre-match latches.  Preserve a
        // real terminal-input fence, but do not let the same stale screen
        // latch re-veto the just-reconciled frame while it is being observed.
        val freshDeckReconciled = effectiveObservation?.let(::isFreshAuthorizedDeckSelection) == true
        val activeQueueEvidence = hasCurrentCandidateQueueEvidence() && !freshDeckReconciled
        val episodeAnchor = if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta") {
            LifecycleTrace.matchmakingInputAnchorForCandidate(now)
        } else {
            null
        }
        val authoritativeTerminalProof = authoritativeTerminalProofOverride
            ?: PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence()
        val savedProgressRecoveryAuthorized = effectiveObservation?.let {
            it.isSavedProgressRecoveryCandidate(
                authoritativeTerminalProof,
                workingOverride,
                pausedOverride,
                inWarOverride,
            ) && observation != null
        } == true
        val preSessionHealthyRecoveryCandidate = observation != null &&
            !observation.currentSessionReady &&
            observation.noActiveMatchmakingEvidence &&
            observation.screen.uppercase() in setOf("HOME", "TOURNAMENT", "DECK_SELECTION", "STARTUP_LAUNCHER")
        return BetaCandidateScreenWatchdog.Snapshot(
            nowMs = now,
            screen = effectiveObservation?.screen,
            dialogScreen = effectiveObservation?.takeIf { it.modalVisible && !it.screen.equals("UNKNOWN", ignoreCase = true) }
                ?.screen
                ?.takeUnless { it in HEALTHY_CANDIDATE_SCREENS },
            visualModalConfirmed = effectiveObservation?.modalVisible == true,
            visualModalFingerprint = effectiveObservation?.centeredModalFingerprint,
            confidence = effectiveObservation?.confidence ?: 0,
            captureConfirmed = observation != null,
            foregroundConfirmed = observation != null && effectiveObservation?.foregroundConfirmed == true,
            pid = effectiveObservation?.pid,
            hwnd = effectiveObservation?.hwnd,
            foregroundIdentity = effectiveObservation?.hwnd,
            working = WorkTimeListener.working,
            paused = PauseStatus.isPause,
            inWar = WarEx.inWar,
            mulligan = WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
            mandatoryRankSurrenderPending = MandatoryRankSurrenderGuard.isPending(),
            // A stale FILL_DECK/GAMEPLAY lifecycle can survive the result
            // event.  The exact rank-progress visual is an independently
            // authorized terminal proof only when this current session has no
            // queue evidence, is not in-war/mulligan, and carries a usable
            // capture identity.  The final restart fence still rechecks the
            // live PID/HWND/window before invoking Core.
            // Lifecycle terminal latches can outlive a freshly launched
            // Hearthstone process.  They are authoritative only after the
            // current Power.log/session is readable; otherwise they must not
            // veto the bounded empty-session startup candidate.
            terminal = (effectiveObservation?.currentSessionReady == true &&
                (GameUtil.isTerminalGameState() || WarEx.war.currentPhase == WarPhaseEnum.GAME_OVER ||
                    PowerLogListener.hasVerifiedCurrentGameTerminalOutcome())) ||
                hasAuthorizedTerminalVisualProof(effectiveObservation),
            authoritativeTerminalProof = authoritativeTerminalProof,
            savedProgressRecoveryAuthorized = savedProgressRecoveryAuthorized,
            currentSessionReady = effectiveObservation?.currentSessionReady == true,
            noActiveMatchmakingEvidence = effectiveObservation?.noActiveMatchmakingEvidence == true &&
                !activeQueueEvidence,
            allowHealthyScreenRecovery = preSessionHealthyRecoveryCandidate,
            observationMissing = observation == null,
            staleObservationAvailable = staleObservation,
            allowExtendedMissingObservationGrace = allowExtendedMissingGrace,
            episodeAnchorMs = episodeAnchor?.atMs,
            episodeAnchorPid = episodeAnchor?.pid,
            episodeAnchorHwnd = episodeAnchor?.hwnd,
        )
    }

    private fun ScreenStateRecovery.FreshScreenObservation.captureIdentityIsUsableForCandidate(
        authoritativeTerminalProof: Boolean = PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence(),
        workingOverride: Boolean? = null,
        pausedOverride: Boolean? = null,
        inWarOverride: Boolean? = null,
    ): Boolean =
        pid > 0L && hwnd.isNotBlank() && confidence >= 85 &&
            (
                screen.uppercase() in setOf("HOME", "TOURNAMENT", "DECK_SELECTION", "STARTUP_LAUNCHER") ||
                    isExactEventQuestCandidate() ||
                    isSavedProgressRecoveryCandidate(
                        authoritativeTerminalProof,
                        workingOverride,
                        pausedOverride,
                        inWarOverride,
                    )
            ) &&
            (isSavedProgressRecoveryCandidate(
                authoritativeTerminalProof,
                workingOverride,
                pausedOverride,
                inWarOverride,
            ) ||
                !currentSessionReady && noActiveMatchmakingEvidence)

    private fun ScreenStateRecovery.FreshScreenObservation.isSavedProgressRecoveryCandidate(
        authoritativeTerminalProof: Boolean,
        workingOverride: Boolean? = null,
        pausedOverride: Boolean? = null,
        inWarOverride: Boolean? = null,
    ): Boolean = SavedProgressRestartPolicy.isEligible(
        SavedProgressRestartPolicy.Snapshot(
            screen = screen,
            currentSessionReady = currentSessionReady,
            authoritativeCompleteProof = authoritativeTerminalProof,
            noActiveMatchmakingEvidence = noActiveMatchmakingEvidence && !hasCurrentCandidateQueueEvidence(),
            inWar = inWarOverride ?: WarEx.inWar,
            mulligan = WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
            working = workingOverride ?: WorkTimeListener.working,
            paused = pausedOverride ?: PauseStatus.isPause,
            captureConfirmed = true,
            foregroundConfirmed = foregroundConfirmed,
            pidAndHwndPresent = pid > 0L && hwnd.isNotBlank(),
            // The observation is returned only by the production authorized-capture path;
            // dispatch re-verifies the native window independently below.
            currentWindowVerified = true,
        ),
    )

    /**
     * The upstream classifier has two intentionally distinct Event Quest
     * proofs. The live structural proof is not necessarily a centered modal
     * frame, so modalVisible must not be required for that exact evidence. A
     * generic/unknown Event Quest-looking label remains fail-closed.
     */
    private fun ScreenStateRecovery.FreshScreenObservation.isExactEventQuestCandidate(): Boolean =
        screen.equals("EVENT_QUEST_OVERLAY", ignoreCase = true) && when (evidence) {
            "event-quest-promo-close-visual" -> modalVisible
            "event-quest-overlay-structural-visual" -> true
            else -> false
        }

    /** Deterministic seam for the missing-observation/queue-fence regression. */
    internal fun candidateSnapshotForTest(
        now: Long,
        observation: ScreenStateRecovery.FreshScreenObservation?,
        rememberAuthorizedObservation: Boolean = false,
        authoritativeTerminalProof: Boolean? = null,
        workingOverride: Boolean? = null,
        pausedOverride: Boolean? = null,
        inWarOverride: Boolean? = null,
    ): BetaCandidateScreenWatchdog.Snapshot {
        val reconciledObservation = observation?.let { reconcileFreshCandidateObservation(it, now) }
        val terminalProof = authoritativeTerminalProof
            ?: PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence()
        if (rememberAuthorizedObservation &&
            reconciledObservation?.captureIdentityIsUsableForCandidate(
                terminalProof,
                workingOverride,
                pausedOverride,
                inWarOverride,
            ) == true
        ) {
            lastCandidateAuthorizedObservation = reconciledObservation
            lastCandidateAuthorizedObservationAtMs = now
        }
        return candidateSnapshot(
            now,
            reconciledObservation,
            terminalProof,
            workingOverride,
            pausedOverride,
            inWarOverride,
        )
    }

    internal fun reconcileCandidateObservationForTest(
        now: Long,
        observation: ScreenStateRecovery.FreshScreenObservation,
    ): ScreenStateRecovery.FreshScreenObservation =
        reconcileFreshCandidateObservation(observation, now)

    /** Production final-fence seam used by the stale-queue regression. */
    internal fun candidateRestartFenceReasonForTest(
        observation: ScreenStateRecovery.FreshScreenObservation,
        pidMatches: Boolean,
        hwndMatches: Boolean,
        currentWindowVerified: Boolean,
        activeQueueEvidence: Boolean = false,
        betaChannel: Boolean = BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL),
        working: Boolean = true,
        paused: Boolean = false,
        inWar: Boolean = false,
        authoritativeTerminalProof: Boolean? = null,
    ): String? {
        val reconciled = reconcileFreshCandidateObservation(observation, System.currentTimeMillis())
        val lifecycleQueueEvidence = hasCurrentCandidateQueueEvidence()
        return BetaCandidateRestartFencePolicy.rejectionReason(
            BetaCandidateRestartFencePolicy.Snapshot(
                betaChannel = betaChannel,
                observationPresent = true,
                working = working,
                paused = paused,
                inWar = inWar,
                mulligan = inWar && WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
                mandatoryRankSurrenderPending = MandatoryRankSurrenderGuard.isPending(),
                noActiveMatchmakingEvidence = reconciled.noActiveMatchmakingEvidence &&
                    !activeQueueEvidence && !lifecycleQueueEvidence,
                currentSessionReady = reconciled.currentSessionReady,
                terminalInputFence = PowerLogListener.hasCurrentGameTerminalInputFence(),
                screen = reconciled.screen,
                lifecycleTerminalLatch = GameUtil.isTerminalGameState() ||
                    WarEx.war.currentPhase == WarPhaseEnum.GAME_OVER,
                authorizedTerminalVisualProof = hasAuthorizedTerminalVisualProof(reconciled),
                authoritativeTerminalProof = authoritativeTerminalProof
                    ?: PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence(),
                foregroundConfirmed = reconciled.foregroundConfirmed,
                pidMatches = pidMatches,
                hwndMatches = hwndMatches,
                currentWindowVerified = currentWindowVerified,
            ),
        )
    }

    private fun hasAuthorizedTerminalVisualProof(
        observation: ScreenStateRecovery.FreshScreenObservation?,
    ): Boolean = observation != null &&
        observation.screen.equals("RANK_PROGRESS_CONTINUATION", ignoreCase = true) &&
        observation.currentSessionReady &&
        observation.noActiveMatchmakingEvidence &&
        observation.pid > 0L && observation.hwnd.isNotBlank() &&
        !WarEx.inWar && WarEx.war.currentPhase != WarPhaseEnum.REPLACE_CARD

    private fun candidateRestartStillSafe(
        observation: ScreenStateRecovery.FreshScreenObservation?,
        currentPidOverride: Long? = null,
        currentHwndOverride: String? = null,
        currentWindowVerifiedOverride: Boolean? = null,
        betaChannelOverride: Boolean? = null,
        workingOverride: Boolean? = null,
        pausedOverride: Boolean? = null,
        inWarOverride: Boolean? = null,
        authoritativeTerminalProofOverride: Boolean? = null,
    ): Boolean = candidateRestartFenceReason(
        observation,
        currentPidOverride,
        currentHwndOverride,
        currentWindowVerifiedOverride,
        betaChannelOverride,
        workingOverride,
        pausedOverride,
        inWarOverride,
        authoritativeTerminalProofOverride,
    ) == null

    /**
     * Keep the full-close restart narrow at the final dispatch boundary.
     * Ordinary pre-session candidates still require an empty/unready session;
     * explicit exceptions are an opponent-disconnect/start-error dialog with
     * no current session (or authoritative completed-game proof), and a
     * terminal season-rank reward stage with current-session terminal proof.
     * A queue visual, active game, mulligan, or manual pause always blocks.
     */
    private fun candidateRestartFenceReason(
        observation: ScreenStateRecovery.FreshScreenObservation?,
        currentPidOverride: Long? = null,
        currentHwndOverride: String? = null,
        currentWindowVerifiedOverride: Boolean? = null,
        betaChannelOverride: Boolean? = null,
        workingOverride: Boolean? = null,
        pausedOverride: Boolean? = null,
        inWarOverride: Boolean? = null,
        authoritativeTerminalProofOverride: Boolean? = null,
    ): String? {
        val currentPid = currentPidOverride ?: GameUtil.findGameProcessIdForDiagnostics()
        val currentHwnd = ScriptStatus.gameHWND
        val currentHwndText = currentHwndOverride ?: currentHwnd?.toString()
        val terminalLatch = GameUtil.isTerminalGameState() ||
            WarEx.war.currentPhase == WarPhaseEnum.GAME_OVER ||
            PowerLogListener.hasVerifiedCurrentGameTerminalOutcome()
        val latestPowerLog = GameUtil.getLatestLogDir()?.resolve(GAME_WAR_LOG_NAME)
        val currentSessionReady = observation?.currentSessionReady == true ||
            CurrentGameScreenReadinessPolicy.isReady(
                gameWindowVerified = currentHwnd?.let { GameUtil.isVerifiedCurrentGameWindow(it) } == true,
                attachedPowerLogPath = PowerLogListener.logFile?.path(),
                currentSessionPowerLogPath = latestPowerLog?.absolutePath,
                powerLogLength = PowerLogListener.logFile?.length() ?: 0L,
            )
        if (observation != null &&
            observation.screen.equals(SavedProgressRestartPolicy.SCREEN, ignoreCase = true)
        ) {
            val savedProgressReason = SavedProgressRestartPolicy.rejectionReason(
                SavedProgressRestartPolicy.Snapshot(
                    screen = observation.screen,
                    currentSessionReady = currentSessionReady,
                    authoritativeCompleteProof = authoritativeTerminalProofOverride
                        ?: PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence(),
                    noActiveMatchmakingEvidence = observation.noActiveMatchmakingEvidence &&
                        !hasCurrentCandidateQueueEvidence(),
                    inWar = inWarOverride ?: WarEx.inWar,
                    mulligan = WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
                    working = workingOverride ?: WorkTimeListener.working,
                    paused = pausedOverride ?: PauseStatus.isPause,
                    captureConfirmed = observation.screenshot != null,
                    foregroundConfirmed = observation.foregroundConfirmed,
                    pidAndHwndPresent = observation.pid > 0L && observation.hwnd.isNotBlank(),
                    currentWindowVerified = currentWindowVerifiedOverride ?:
                        GameUtil.isVerifiedCurrentGameWindow(currentHwnd, observation.pid),
                ),
            )
            if (savedProgressReason != null) return savedProgressReason
        }
        val activeQueueEvidence = hasCurrentCandidateQueueEvidence()
        return BetaCandidateRestartFencePolicy.rejectionReason(
            BetaCandidateRestartFencePolicy.Snapshot(
                betaChannel = betaChannelOverride ?: BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL),
                observationPresent = observation != null,
                working = workingOverride ?: WorkTimeListener.working,
                paused = pausedOverride ?: PauseStatus.isPause,
                inWar = inWarOverride ?: WarEx.inWar,
                mulligan = WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
                mandatoryRankSurrenderPending = MandatoryRankSurrenderGuard.isPending(),
                noActiveMatchmakingEvidence = observation?.noActiveMatchmakingEvidence == true && !activeQueueEvidence,
                currentSessionReady = currentSessionReady,
                terminalInputFence = PowerLogListener.hasCurrentGameTerminalInputFence(),
                screen = observation?.screen ?: "UNKNOWN",
                lifecycleTerminalLatch = terminalLatch,
                authorizedTerminalVisualProof = hasAuthorizedTerminalVisualProof(observation),
                authoritativeTerminalProof = authoritativeTerminalProofOverride
                    ?: PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence(),
                foregroundConfirmed = observation?.foregroundConfirmed == true,
                pidMatches = observation != null && currentPid == observation.pid,
                hwndMatches = observation != null && currentHwndText == observation.hwnd,
                currentWindowVerified = currentWindowVerifiedOverride ?: (observation != null &&
                    GameUtil.isVerifiedCurrentGameWindow(currentHwnd, observation.pid)),
            ),
        )
    }

    private val HEALTHY_CANDIDATE_SCREENS = setOf(
        "HOME",
        "HOME_TASK_OVERLAY",
        "TOURNAMENT",
        "DECK_SELECTION",
        "MATCHMAKING",
        "COLLECTION",
        "GAME_MODE",
        "GAMEPLAY",
    )

    /** Final-dispatch queue evidence is shared by live and test seams. */
    private fun hasCurrentCandidateQueueEvidence(): Boolean =
        LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
            LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()

    /** Beta-only, always-on guard for failed startup handoffs and native crash dialogs. */
    private fun startStartupFailureMonitor() {
        if (!BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL) ||
            !lifecycleStarted || startupFailureMonitor?.isDone == false
        ) return
        // This monitor is a core Beta safety path, not an optional recovery
        // extension. Its lifecycle must not depend on the user-configurable
        // ScreenRecoveryRuntime feature flag.
        val generation = startupFailureGeneration.get()
        val task = startupFailureMonitorExecutor().scheduleWithFixedDelay({
            if (isStartupFailureGenerationCurrent(generation)) {
                runRetainedMonitorProbe("BETA_STARTUP_RECOVERY_OBSERVATION") {
                    detectStartupFailure(generation)
                }
            }
        }, STARTUP_FAILURE_MONITOR_INTERVAL_MS, STARTUP_FAILURE_MONITOR_INTERVAL_MS, TimeUnit.MILLISECONDS)
        startupFailureMonitor = task
        log.info {
            "BETA_STARTUP_RECOVERY_MONITOR_STARTED intervalMs=$STARTUP_FAILURE_MONITOR_INTERVAL_MS " +
                "generation=$generation optionalExtensionsEnabled=${ScreenRecoveryRuntime.isEnabled()}"
        }
    }

    private fun isStartupFailureGenerationCurrent(generation: Long): Boolean =
        lifecycleStarted && startupFailureGeneration.get() == generation &&
            BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL)

    internal fun startupFailureMonitorScheduledForTest(): Boolean =
        startupFailureMonitor?.let { !it.isDone && !it.isCancelled } == true

    internal fun powerLogNoProgressMonitorScheduledForTest(): Boolean =
        powerLogNoProgressMonitor?.let { !it.isDone && !it.isCancelled } == true

    internal fun powerLogNoProgressMonitorUsesDedicatedExecutorForTest(channel: String): Boolean =
        BuildChannel.identityToken(channel) == "beta"

    private fun startupFailureMonitorExecutor(channel: String = BuildInfo.RELEASE_CHANNEL): ScheduledExecutorService =
        if (BuildChannel.identityToken(channel) == "beta") betaStartupFailureMonitorExecutor else EXTRA_THREAD_POOL

    private fun missingGameRecoveryDeadlineExecutor(channel: String = BuildInfo.RELEASE_CHANNEL): ScheduledExecutorService =
        if (BuildChannel.identityToken(channel) == "beta") betaMissingGameRecoveryDeadlineExecutor else EXTRA_THREAD_POOL

    internal fun startupFailureMonitorUsesDedicatedExecutorForTest(channel: String): Boolean =
        startupFailureMonitorExecutor(channel) === betaStartupFailureMonitorExecutor

    internal fun missingGameRecoveryDeadlineUsesDedicatedExecutorForTest(channel: String): Boolean =
        missingGameRecoveryDeadlineExecutor(channel) === betaMissingGameRecoveryDeadlineExecutor

    internal fun missingGameRecoveryDeadlineScheduledForTest(): Boolean =
        betaMissingGameRecoveryDeadline.scheduledForTest()

    internal fun missingGameRecoveryDeadlineTokenForTest(): Long =
        betaMissingGameRecoveryDeadline.currentTokenForTest()

    internal fun missingGameRecoveryDeadlineForTest(): BetaMissingGameRecoveryDeadline =
        betaMissingGameRecoveryDeadline

    /** Test seam for the same reservation boundary used by the timer path. */
    internal fun reserveMissingGameRecoveryRestartForTest(deadlineToken: Long, nowMs: Long): Boolean =
        betaMissingGameRecoveryDeadline.runIfCurrent(deadlineToken) {
            recordMissingGameRecoveryRestart(nowMs = nowMs, cancelDeadline = false)
        } ?: false

    internal fun cancelMissingGameRecoveryDeadlineForTest() {
        betaMissingGameRecoveryDeadline.cancel()
    }

    /**
     * A current-session CREATE_GAME is stronger than the pre-session
     * transport absence that armed the independent deadline. Disarm that
     * generation immediately; the ordinary active-game/session fences remain
     * responsible for any later client failure.
     */
    internal fun onCurrentGameSessionBound(reason: String = "current-session-bound") {
        if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) != "beta") return
        val wasScheduled = betaMissingGameRecoveryDeadline.scheduledForTest()
        betaMissingGameRecoveryDeadline.cancel()
        if (wasScheduled) {
            log.info {
                "BETA_MISSING_GAME_RECOVERY_DEADLINE_CANCELLED " +
                    "reason=$reason acceptance=current-session-bound"
            }
        }
    }

    /** Test seam for the same executor selector used by the production monitor. */
    internal fun scheduleStartupFailureMonitorProbeForTest(
        channel: String,
        probe: () -> Unit,
    ): ScheduledFuture<*> = startupFailureMonitorExecutor(channel).schedule(probe, 0, TimeUnit.MILLISECONDS)

    /** The Beta missing-game continuation must not share the OCR/screen pool. */
    internal fun missingGameRecoveryDispatchExecutorIsolatedForTest(): Boolean =
        missingGameRecoveryDispatchExecutor() === missingGameRecoveryExecutor

    internal fun missingGameRecoveryDispatchUsesDedicatedExecutorForTest(channel: String): Boolean =
        missingGameRecoveryDispatchExecutor(channel) === missingGameRecoveryExecutor

    private fun missingGameRecoveryDispatchExecutor(channel: String = BuildInfo.RELEASE_CHANNEL): Executor =
        if (BuildChannel.identityToken(channel) == "beta") missingGameRecoveryExecutor else EXTRA_THREAD_POOL

    private fun submitMissingGameRecoveryContinuation(
        channel: String = BuildInfo.RELEASE_CHANNEL,
        continuation: () -> Unit,
    ) {
        missingGameRecoveryDispatchExecutor(channel).execute(continuation)
    }

    /** Test seam that delegates through the same production dispatch boundary. */
    internal fun submitMissingGameRecoveryContinuationForTest(
        channel: String,
        continuation: () -> Unit,
    ) = submitMissingGameRecoveryContinuation(channel, continuation)

    private fun detectStartupFailure(recoveryGeneration: Long) {
        if (!isStartupFailureGenerationCurrent(recoveryGeneration) || !WorkTimeListener.working ||
            PauseStatus.isPause || PowerLogListener.replayingExistingLog
        ) return

        val now = System.currentTimeMillis()
        val pid = GameUtil.findGameProcessIdForDiagnostics()
        if (pid != null) startupHandoffActivity.reset()
        val processStartedAt = pid?.let { gamePid ->
            runCatching { GameUtil.findProcessStartedAtForDiagnostics(gamePid) }.getOrNull()
        }
        if (pid != lastObservedGamePid) {
            startupFailureSinceMs = processStartedAt ?: now
            lastObservedGamePid = pid
        } else if (startupFailureSinceMs == 0L) {
            startupFailureSinceMs = processStartedAt ?: now
        }

        val latestPowerLog = GameUtil.getLatestLogDir()?.resolve(club.xiaojiawei.hsscript.consts.GAME_WAR_LOG_NAME)
        val sessionLog = latestPowerLog?.takeIf { candidate ->
            candidate.isFile && candidate.canRead() && PowerLogSessionBindingPolicy.isSessionFileForProcess(
                powerLogPath = candidate.absolutePath,
                gameLogsRoot = candidate.parentFile?.parent,
                lastModifiedMs = candidate.lastModified(),
                processStartedAtMs = processStartedAt,
            )
        }
        if (sessionLog != null &&
            PowerLogListener.logFile?.path() != sessionLog.absolutePath
        ) {
            val bound = runCatching { PowerLogListener.bindCurrentSessionIfAvailable() }.getOrDefault(false)
            log.info {
                "BETA_STARTUP_POWER_LOG_BIND result=${when { !bound -> "PENDING"; sessionLog.length() > 0L -> "BOUND"; else -> "ATTACHED_EMPTY" }} " +
                    "pid=${pid ?: "none"} path=${sessionLog.absolutePath} length=${sessionLog.length()}"
            }
        }

        val powerLogLength = sessionLog?.length() ?: 0L
        val powerLogAge = sessionLog?.let { (now - it.lastModified()).coerceAtLeast(0L) } ?: Long.MAX_VALUE
        val powerLogIsCurrentSession = sessionLog != null
        val phase = WarEx.war.currentPhase
        val terminal = phase == WarPhaseEnum.GAME_OVER || GameUtil.isTerminalGameState()
        // Global mode/phase and screen latches outlive the client process.
        // They describe a live game only while that exact game process exists.
        val liveMatch = pid != null && (WarEx.inWar || phase == WarPhaseEnum.REPLACE_CARD)
        // A queue click is a useful safety fence while a game may still be
        // launching. Once the current-session Power.log segment has complete
        // terminal proof, that old queue intent cannot veto restoring a game
        // process which is now absent.
        val acceptedCleanupProof = pid == null && !MandatoryRankSurrenderGuard.isPending() &&
            MandatoryRankSurrenderGuard.isTerminalCleanupPending()
        val authoritativeTerminalPowerLog =
            PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence() || acceptedCleanupProof
        // Preserve the older process-owned latch semantics for activeMatchmaking;
        // a fresh visual gets its own short missing-client veto below.
        val activeMatchmakingScreen = pid != null && LifecycleTrace.hasRecentActiveMatchmakingScreen()
        val freshMatchmakingVisual = LifecycleTrace.hasRecentActiveMatchmakingScreen()
        val recentMatchmakingIntent = LifecycleTrace.hasRecentMatchmakingInputIntent()
        val activeOrRecentMatchmaking = activeMatchmakingScreen || recentMatchmakingIntent
        // A missing diagnostic PID is not proof that the client exited. The
        // independent process probe must also say "absent"; probe failures
        // are fail-closed and return before any missing-game handoff.
        val gameProcessAlive = if (pid == null) {
            probeGameAliveForMissingRecovery { GameUtil.isAliveOfGame() }
        } else {
            true
        }
        if (pid == null && gameProcessAlive) {
            log.info {
                "BETA_MISSING_GAME_RECOVERY action=WAIT reason=game-alive-probe-not-absent " +
                    "dispatch=false"
            }
            return
        }
        val hwnd = ScriptStatus.gameHWND
        val stalledFrom = processStartedAt ?: startupFailureSinceMs
        val currentMode = Mode.currMode?.name ?: "NONE"
        val expectedMode = Mode.nextMode?.name ?: currentMode
        val handoffContext = StartupHandoffActivityTracker.Context(
            working = WorkTimeListener.working,
            paused = PauseStatus.isPause,
            automaticPause = PauseStatus.isAutomaticPause,
            recoveryPending = false,
            replaying = PowerLogListener.replayingExistingLog,
            inWar = liveMatch,
            terminalState = terminal,
            screen = if (currentMode in setOf("NONE", "STARTUP") && expectedMode in setOf("NONE", "STARTUP")) {
                NoProgressWatchdog.ScreenExpectation.STARTUP
            } else {
                NoProgressWatchdog.ScreenExpectation.UNKNOWN
            },
            mode = currentMode,
            expectedMode = expectedMode,
            gameProcessAlive = pid != null,
            powerLogPath = sessionLog?.absolutePath,
        )
        val startupChainActive = startupHandoffActivity.shouldDeferNoProgress(handoffContext, now)
        if (pid == null) {
            if (StartupQuestOverlayRecoveryFence.reconcileExitedGameForMissingRecovery(
                    gameProcessAlive = gameProcessAlive,
                    activeGame = liveMatch,
                    activeMatchmaking = activeOrRecentMatchmaking,
                    terminalState = terminal,
                    recentMatchmakingIntent = recentMatchmakingIntent,
                    working = WorkTimeListener.working,
                    paused = PauseStatus.isPause,
                )
            ) {
                log.info {
                    "BETA_MISSING_GAME_RECOVERY_QUEST_FENCE_RECONCILED " +
                        "reason=observed-overlay-client-exited exactProcessPresent=false dispatch=CONTINUE"
                }
            }
            handleMissingGameRecovery(
                recoveryGeneration = recoveryGeneration,
                state = missingGameRecoveryState,
                startupChainActive = startupChainActive,
                activeGame = liveMatch,
                activeMatchmaking = activeMatchmakingScreen,
                freshMatchmakingVisual = freshMatchmakingVisual,
                terminalState = terminal,
                authoritativeTerminalProof = authoritativeTerminalPowerLog,
                recentMatchmakingIntent = recentMatchmakingIntent,
                gameProcessAlive = gameProcessAlive,
                now = now,
            )
            return
        }
        val currentPid = pid ?: return
        val windowMatchesPid = hwnd != null &&
            runCatching {
                GameUtil.isVerifiedCurrentGameWindow(hwnd, currentPid) &&
                    ProcessHandle.of(currentPid).orElse(null)?.isAlive == true
            }.getOrDefault(false)
        // A native Hearthstone crash dialog is actionable only with the exact
        // game process. The no-client branch above intentionally bypasses this
        // unbounded enumeration and goes through the guarded missing-game
        // policy instead.
        val dialog = probeApplicationErrorDialog(currentPid) {
            WindowsApplicationErrorDialogProbe.detect()?.asPolicyEvidence()
        }
        if (LiveMissingGameRecoveryPolicy.shouldWaitForMissingGameEvidence(
                gameAlive = true,
                activeGame = liveMatch,
                activeMatchmaking = activeMatchmakingScreen,
                terminalState = terminal,
                recentMatchmakingIntent = recentMatchmakingIntent,
                authoritativeTerminalProof = authoritativeTerminalPowerLog,
            )
        ) {
            missingGameRecoveryState = LiveMissingGameRecoveryPolicy.State()
            log.info {
                "BETA_MISSING_GAME_RECOVERY action=WAIT reason=active-or-terminal-evidence " +
                    "terminal=$terminal liveMatch=$liveMatch activeOrRecentMatchmaking=$activeOrRecentMatchmaking " +
                    "dispatch=false"
            }
            return
        }
        val retainArmedPreSessionDeadline = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta" &&
            LiveMissingGameRecoveryPolicy.shouldRetainArmedPreSessionDeadline(
                exactBetaChannel = true,
                state = missingGameRecoveryState,
                gameProcessAlive = true,
                currentSessionPowerLog = powerLogIsCurrentSession,
                powerLogLength = powerLogLength,
                activeGame = liveMatch,
                activeMatchmaking = activeMatchmakingScreen,
                terminalState = terminal,
                authoritativeTerminalProof = authoritativeTerminalPowerLog,
            )
        if (!retainArmedPreSessionDeadline) {
            missingGameRecoveryState = LiveMissingGameRecoveryPolicy.State()
        }
        missingGameExhaustionNotified = false
        if (shouldDeferStartupFailureRecovery(startupChainActive, dialog != null)) {
            log.debug {
                "BETA_STARTUP_RECOVERY action=WAIT reason=startup-chain-active " +
                "gamePid=$currentPid powerLogCurrent=$powerLogIsCurrentSession"
            }
            return
        }
        val decision = startupFailurePolicy.observe(
            BetaStartupFailureRecoveryPolicy.Snapshot(
                nowMs = now,
                stalledForMs = (now - stalledFrom).coerceAtLeast(0L),
                working = WorkTimeListener.working,
                paused = PauseStatus.isPause,
                terminalState = terminal,
                liveMatch = liveMatch,
                processAlive = true,
                currentPid = currentPid,
                processStartedAtMs = processStartedAt,
                gameWindowMatchesPid = windowMatchesPid,
                powerLogIsCurrentSession = powerLogIsCurrentSession,
                powerLogLength = powerLogLength,
                powerLogAgeMs = powerLogAge,
                knownUsableScreen = false,
                dialog = dialog,
            ),
        )
        logStartupFailureDecision(decision, currentPid, powerLogIsCurrentSession, powerLogLength, dialog)
        if (decision.action != BetaStartupFailureRecoveryPolicy.Action.WAIT) {
            dispatchStartupFailureRecovery(recoveryGeneration, decision, currentPid)
        }
    }

    private fun handleMissingGameRecovery(
        recoveryGeneration: Long,
        state: LiveMissingGameRecoveryPolicy.State,
        startupChainActive: Boolean,
        activeGame: Boolean,
        activeMatchmaking: Boolean,
        freshMatchmakingVisual: Boolean,
        terminalState: Boolean,
        authoritativeTerminalProof: Boolean,
        recentMatchmakingIntent: Boolean,
        gameProcessAlive: Boolean,
        now: Long,
    ) {
        val guardian = readCurrentGuardianRunState(Instant.ofEpochMilli(now))
        val exactBetaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta"
        val maxStarterChainAttempts = if (exactBetaChannel) {
            LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS
        } else {
            LiveMissingGameRecoveryPolicy.MAX_STARTER_CHAIN_ATTEMPTS
        }
        val evaluation = LiveMissingGameRecoveryPolicy.evaluate(
            state,
            LiveMissingGameRecoveryPolicy.Evidence(
                identityMatches = guardian?.identityMatches == true &&
                    System.getProperty("hs.script.launch.source") == "shortcut",
                heartbeatAgeMs = guardian?.heartbeatAgeMs ?: Long.MAX_VALUE,
                runningIntent = guardian?.intent == "RUNNING",
                working = WorkTimeListener.working && guardian?.working == true,
                paused = PauseStatus.isPause || guardian?.paused != false,
                gameAlive = gameProcessAlive,
                activeGame = activeGame,
                activeMatchmaking = activeMatchmaking,
                freshMatchmakingVisual = freshMatchmakingVisual,
                terminalState = terminalState,
                authoritativeTerminalProof = authoritativeTerminalProof,
                recentMatchmakingIntent = recentMatchmakingIntent,
                startupChainActive = startupChainActive,
                nowMs = now,
            ),
            maxStarterChainAttempts = maxStarterChainAttempts,
            allowStartupChainRecoveryAfterMissingGrace = exactBetaChannel,
        )
        val committedState = commitMissingGameRecoveryEvaluation(
            previousState = state,
            evaluation = evaluation,
            exactBetaChannel = exactBetaChannel,
        )
        missingGameRecoveryState = committedState
        when (evaluation.decision) {
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN ->
                dispatchMissingGameRecovery(recoveryGeneration, evaluation.state)
            LiveMissingGameRecoveryPolicy.Decision.EXHAUSTED -> if (!missingGameExhaustionNotified) {
                missingGameExhaustionNotified = true
                log.error {
                    "BETA_MISSING_GAME_RECOVERY_EXHAUSTED attempts=${evaluation.state.attempts} " +
                        "limit=$maxStarterChainAttempts " +
                        "action=ALERT_AND_KEEP_JAVA_ALIVE"
                }
                SystemUtil.notice(
                    "Hearthstone is still not running after bounded recovery. The script remains alive; " +
                        "check Battle.net or use Start to retry.",
                )
            }
            else -> log.debug {
                "BETA_MISSING_GAME_RECOVERY action=${evaluation.decision} " +
                    "attempts=${evaluation.state.attempts} identityMatches=${guardian?.identityMatches == true} " +
                    "heartbeatAgeMs=${guardian?.heartbeatAgeMs ?: "unknown"} " +
                    "startupChainActive=$startupChainActive"
            }
        }
    }

    /**
     * A transient guardian-read veto must not erase an already armed Beta
     * handoff deadline. The deadline callback performs the same guardian
     * identity/heartbeat check immediately before restart, so retaining the
     * accounting state is safe while the monitor remains fail-closed.
     */
    private fun commitMissingGameRecoveryEvaluation(
        previousState: LiveMissingGameRecoveryPolicy.State,
        evaluation: LiveMissingGameRecoveryPolicy.Evaluation,
        exactBetaChannel: Boolean,
    ): LiveMissingGameRecoveryPolicy.State = if (
        exactBetaChannel &&
        (previousState.initialHandoffPending ||
            previousState.missingSinceMs > 0L ||
            previousState.attempts > 0) &&
        evaluation.decision == LiveMissingGameRecoveryPolicy.Decision.WAIT_UNVERIFIED
    ) {
        previousState
    } else {
        evaluation.state
    }

    /**
     * A minted terminal-cleanup capability records that this game's complete
     * terminal proof was accepted. Preserve that evidence after process exit,
     * when the old Power.log can no longer bind as the current process session.
     */
    private fun hasCompleteTerminalProofForMissingProcess(): Boolean {
        val gameAlive = GameUtil.isAliveOfGame()
        return PowerLogListener.hasCurrentGameCompleteTerminalPowerLogEvidence() ||
            (!gameAlive && !MandatoryRankSurrenderGuard.isPending() &&
                MandatoryRankSurrenderGuard.isTerminalCleanupPending())
    }

    /** Lifecycle screen telemetry is authoritative only while its client exists. */
    private fun hasActiveMatchmakingForLiveProcess(): Boolean = GameUtil.isAliveOfGame() &&
        LifecycleTrace.hasRecentActiveMatchmakingScreen()

    private fun dispatchMissingGameRecovery(
        recoveryGeneration: Long,
        state: LiveMissingGameRecoveryPolicy.State,
        deadlineToken: Long? = null,
    ) {
        if (!missingGameRecoveryDispatchInFlight.compareAndSet(false, true)) return
        try {
            submitMissingGameRecoveryContinuation {
            var chainAttempted = false
            try {
                val terminalProof = hasCompleteTerminalProofForMissingProcess()
                if (!isStartupFailureGenerationCurrent(recoveryGeneration) || !WorkTimeListener.working ||
                    PauseStatus.isPause || GameUtil.isAliveOfGame() ||
                    !LiveMissingGameRecoveryPolicy.mayRecoverPastReplaceCard(
                        phaseIsReplaceCard = WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
                        authoritativeTerminalProof = terminalProof,
                    ) ||
                    (GameUtil.isTerminalGameState() && !terminalProof) ||
                    hasActiveMatchmakingForLiveProcess() ||
                    (!terminalProof &&
                        LifecycleTrace.hasRecentMatchmakingInputIntent()) ||
                    System.getProperty("hs.script.launch.source") != "shortcut"
                ) {
                    log.info {
                        "BETA_MISSING_GAME_RECOVERY_SUPPRESSED reason=state-changed-before-dispatch " +
                            "dispatch=false pause=${PauseStatus.isPause} gameAlive=${GameUtil.isAliveOfGame()} " +
                            "inWar=${WarEx.inWar}"
                    }
                    return@submitMissingGameRecoveryContinuation
                }
                val stateAuthorized = {
                    val latestGuardian = readCurrentGuardianRunState()
                    isStartupFailureGenerationCurrent(recoveryGeneration) && WorkTimeListener.working &&
                        !PauseStatus.isPause && !GameUtil.isAliveOfGame() &&
                        LiveMissingGameRecoveryPolicy.mayRecoverPastReplaceCard(
                            phaseIsReplaceCard = WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
                            authoritativeTerminalProof = terminalProof,
                        ) &&
                        (!GameUtil.isTerminalGameState() || terminalProof) &&
                        !hasActiveMatchmakingForLiveProcess() &&
                        (terminalProof ||
                            !LifecycleTrace.hasRecentMatchmakingInputIntent()) &&
                        latestGuardian?.identityMatches == true && latestGuardian.intent == "RUNNING" &&
                        latestGuardian.working && !latestGuardian.paused &&
                        latestGuardian.heartbeatAgeMs in 0..GuardianRunStateReader.MAX_HEARTBEAT_AGE_MS
                }
                val exactBetaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta"
                // Do not mint the Beta handoff capability from this predicate.
                // LiveMissingGameRecoveryDispatch evaluates it before and after
                // Mode.recover(), and an old queued starter lane could consume
                // a side-effectful permit before Core serializes the restart.
                // Exact Beta arms at the Core afterClientTerminated boundary;
                // RC retains its previous scoped-gate behavior.
                val authorized = if (exactBetaChannel) {
                    stateAuthorized
                } else {
                    {
                        stateAuthorized() && ActionDispatchGate.allowBetaMissingGameRecovery(
                            handoffStillAuthorized = stateAuthorized,
                            onHandoffAccepted = { false },
                        )
                    }
                }
                if (!authorized()) {
                    val latestGuardian = readCurrentGuardianRunState()
                    log.warn {
                        "BETA_MISSING_GAME_RECOVERY_SUPPRESSED reason=guardian-or-action-gate " +
                            "dispatch=false identityMatches=${latestGuardian?.identityMatches == true} " +
                            "heartbeatAgeMs=${latestGuardian?.heartbeatAgeMs ?: "unknown"}"
                    }
                    return@submitMissingGameRecoveryContinuation
                }
                val restartAccepted = if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta") {
                    if (deadlineToken == null) {
                        recordMissingGameRecoveryRestart(
                            nowMs = System.currentTimeMillis(),
                            cancelDeadline = true,
                        )
                    } else {
                        betaMissingGameRecoveryDeadline.runIfCurrent(deadlineToken) {
                            recordMissingGameRecoveryRestart(
                                nowMs = System.currentTimeMillis(),
                                cancelDeadline = false,
                            )
                        } ?: false
                    }
                } else {
                    true
                }
                if (!restartAccepted) {
                    log.warn {
                        "BETA_MISSING_GAME_RECOVERY_RESTART_SUPPRESSED " +
                            "reason=budget-exhausted-before-core-restart dispatch=false"
                    }
                    return@submitMissingGameRecoveryContinuation
                }
                if (exactBetaChannel) {
                    // Any capability left by a queued pre-restart handoff is
                    // for the old generation.  Clear it before Core's close;
                    // Core's afterClientTerminated callback arms exactly one
                    // fresh capability for the new starter chain.
                    StarterConfig.invalidatePendingGameStartupForRecovery()
                    ActionDispatchGate.invalidateBetaMissingGameRecoveryHandoffForRestart()
                }
                log.warn {
                    "BETA_MISSING_GAME_RECOVERY action=RESTART_CONFIGURED_STARTER_CHAIN " +
                        "thresholdMs=${LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS} " +
                        "attempts=${missingGameRecoveryState.attempts} " +
                        "acceptance=final-gate-authorized"
                }
                val result = LiveMissingGameRecoveryDispatch.restartToStartup(
                    decision = LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
                    stillAuthorized = authorized,
                    recoverModeToStartup = {
                        Mode.recover(ModeEnum.STARTUP, "beta-missing-game-recovery", enterStrategy = false)
                    },
                    // Core.restartFromIdleWatchdog() is the Beta serialized
                    // close-and-restart primitive and resets Mode before its
                    // final guardian/process gate. Calling Mode.recover here
                    // first can mutate that gate, spend the one Beta attempt,
                    // and then suppress the actual Core request. RC keeps the
                    // legacy mode-reset-before-starter ordering below.
                    recoverModeBeforeStarterChain = !exactBetaChannel,
                    startConfiguredStarterChain = {
                        chainAttempted = true
                        if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) != "beta") {
                            // Release Candidate keeps the prior starter-chain
                            // behavior; the forced Core restart is Beta-only.
                            StarterConfig.starter.start()
                        } else {
                            val restart = BetaMissingGameRecoveryFinalDispatch.dispatch(
                                deadline = betaMissingGameRecoveryDeadline,
                                deadlineToken = deadlineToken,
                                channel = BuildInfo.RELEASE_CHANNEL,
                                stillAuthorized = stateAuthorized,
                                gameAlive = { GameUtil.isAliveOfGame() },
                                beforeStarterChain = {
                                    ActionDispatchGate.allowBetaMissingGameRecovery(
                                        handoffStillAuthorized = stateAuthorized,
                                        onHandoffAccepted = {
                                            acceptMissingGameRecoveryHandoff(System.currentTimeMillis())
                                        },
                                    )
                                },
                                requestRestart = { beforeStarterChain, afterRestartCompleted ->
                                    // This is the same serialized close-and-starter
                                    // primitive used by the known-good watchdog path.
                                    // With no Hearthstone PID, killGame is a no-op;
                                    // the important effect is a fresh configured
                                    // startup chain after the final state recheck.
                                    // Core's API is Unit-returning and can suppress
                                    // an overlapping restart, so sync=true plus the
                                    // close callback is the authoritative acceptance
                                    // signal. Do not re-arm on request intent alone.
                                    var clientTerminationObserved = false
                                    var handoffCapabilityArmed = false
                                    Core.restartFromIdleWatchdog(
                                        sync = true,
                                        afterClientTerminated = {
                                            clientTerminationObserved = true
                                            handoffCapabilityArmed = beforeStarterChain()
                                        },
                                    )
                                    if (!clientTerminationObserved || !handoffCapabilityArmed) {
                                        false
                                    } else {
                                        afterRestartCompleted()
                                        true
                                    }
                                },
                                onRestartCompleted = {
                                    // Rearm only after the serialized restart
                                    // boundary completes. An intent or permit
                                    // alone must not create a new generation.
                                    markStartupRequested(
                                        reason = "beta-missing-game-restart",
                                        now = System.currentTimeMillis(),
                                    )
                                },
                                onRestartAccepted = {
                                    if (deadlineToken != null) {
                                        betaMissingGameRecoveryDeadline.cancelIfCurrent(deadlineToken)
                                    }
                                },
                            )
                            if (restart == MissingGameRestartDispatch.Result.RESTART_REQUESTED) {
                                log.warn {
                                    "BETA_MISSING_GAME_RECOVERY_RESTART_REQUESTED " +
                                        "action=CORE_IDLE_WATCHDOG_RESTART " +
                                        "acceptance=awaiting-authoritative-game-process"
                                }
                            } else {
                                log.warn {
                                    "BETA_MISSING_GAME_RECOVERY_RESTART_SUPPRESSED " +
                                        "reason=state-changed-before-core-restart dispatch=false"
                                }
                            }
                        }
                    },
                )
                when (result) {
                    LiveMissingGameRecoveryDispatch.Result.STARTER_CHAIN_DISPATCHED -> {
                        log.info {
                            "BETA_MISSING_GAME_RECOVERY_CHAIN_REQUESTED " +
                                "attempt=${missingGameRecoveryState.attempts} " +
                                "acceptance=awaiting-authoritative-game-process"
                        }
                    }
                    LiveMissingGameRecoveryDispatch.Result.BLOCKED -> log.warn {
                        "BETA_MISSING_GAME_RECOVERY_CHAIN_BLOCKED reason=state-changed dispatch=false"
                    }
                    LiveMissingGameRecoveryDispatch.Result.NO_ACTION -> Unit
                }
            } catch (error: Throwable) {
                log.error(error) {
                    "BETA_MISSING_GAME_RECOVERY_DISPATCH_FAILED chainAttempted=$chainAttempted " +
                        "attempts=${missingGameRecoveryState.attempts} watchdog=RETAINED"
                }
            } finally {
                missingGameRecoveryDispatchInFlight.set(false)
            }
            }
        } catch (error: Throwable) {
            missingGameRecoveryDispatchInFlight.set(false)
            log.error(error) { "BETA_MISSING_GAME_RECOVERY_SUBMISSION_FAILED watchdog=RETAINED" }
        }
    }

    /**
     * Account the forced restart after the final recovery gate and read the
     * current shared state instead of the tick's stale immutable snapshot.
     * Multiple launcher lanes can cross the async gate before the next
     * 10-second monitor tick; accounting must remain monotonic and stop at the
     * policy budget rather than repeating the same attempt number forever.
     */
    private fun recordMissingGameRecoveryRestart(
        nowMs: Long,
        cancelDeadline: Boolean,
    ): Boolean =
        synchronized(missingGameRecoveryAccountingLock) {
            val accounting = BetaMissingGameGenerationAccounting.recordForcedRestart(
                state = missingGameRecoveryState,
                nowMs = nowMs,
            )
            missingGameRecoveryState = accounting.state
            if (!accounting.accepted) {
                log.warn {
                    "BETA_MISSING_GAME_RECOVERY_RESTART_REJECTED " +
                        "attempts=${missingGameRecoveryState.attempts} " +
                        "limit=${LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS} " +
                        "acceptance=budget-exhausted-before-core-restart dispatch=false"
                }
                false
            } else {
                if (cancelDeadline) betaMissingGameRecoveryDeadline.cancel()
                missingGameExhaustionNotified = false
                log.warn {
                    "BETA_MISSING_GAME_RECOVERY_RESTART_ACCEPTED " +
                        "attempt=${missingGameRecoveryState.attempts} " +
                        "limit=${LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS} " +
                        "acceptance=final-gate-before-core-restart " +
                        "transportConfirmed=false"
                }
                true
            }
        }

    private fun acceptMissingGameRecoveryHandoff(
        nowMs: Long,
        acceptance: String = "final-gate-before-transport",
    ): Boolean =
        synchronized(missingGameRecoveryAccountingLock) {
            val current = missingGameRecoveryState
            missingGameRecoveryState = BetaMissingGameGenerationAccounting.acceptHandoff(current, nowMs)
            if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta") {
                armMissingGameRecoveryDeadline(nowMs)
            }
            log.info {
                "BETA_MISSING_GAME_RECOVERY_HANDOFF_ACCEPTED " +
                    "attempt=${missingGameRecoveryState.attempts} " +
                    "initialGenerationHandoff=${current.initialHandoffPending} " +
                    "acceptance=$acceptance"
            }
            true
        }

    /**
     * Arm the independent Beta deadline from the first normal startup
     * transport in a fresh generation.  A regular GameStarter handoff is not
     * the missing-game ActionDispatchGate capability, so it cannot call
     * [acceptMissingGameRecoveryHandoff] through that path.  Without this
     * bridge, a clientless first startup waits on the monitor's synchronous
     * probes and can miss the 120-second recovery boundary.
     *
     * The first transport is the only eligible baseline for a generation;
     * later starter retries must not reset the deadline.  The final timer
     * dispatch still rechecks the complete Beta/guardian/pause/queue/process
     * fences before requesting a restart.
     */
    internal fun markStartupHandoffTransportDispatched(
        nowMs: Long,
        gameProcessAbsent: Boolean,
    ): Boolean {
        if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) != "beta" ||
            !gameProcessAbsent || PauseStatus.isPause || !WorkTimeListener.working
        ) return false
        return synchronized(missingGameRecoveryAccountingLock) {
            val state = missingGameRecoveryState
            if (!state.initialHandoffPending || state.attempts > 0) {
                false
            } else {
                acceptMissingGameRecoveryHandoff(
                    nowMs = nowMs,
                    acceptance = "startup-handoff-transport-observed",
                )
            }
        }
    }

    /**
     * Arm the Beta deadline from the authoritative handoff, not from a
     * monitor observation.  The monitor may be blocked in a native/process
     * probe; this timer still reaches the guarded restart continuation.
     */
    private fun armMissingGameRecoveryDeadline(handoffAtMs: Long) {
        val recoveryGeneration = startupFailureGeneration.get()
        val deadlineToken = betaMissingGameRecoveryDeadline.arm(
            handoffAtMs = handoffAtMs,
            nowMs = System.currentTimeMillis(),
        ) { deadlineToken ->
            val tokenCurrent = betaMissingGameRecoveryDeadline.isCurrent(deadlineToken)
            val generationCurrent = isStartupFailureGenerationCurrent(recoveryGeneration)
            val state = synchronized(missingGameRecoveryAccountingLock) {
                val current = missingGameRecoveryState
                val normalized = normalizeMissingGameRecoveryDeadlineBaseline(current, handoffAtMs)
                if (normalized != current) missingGameRecoveryState = normalized
                normalized
            }
            if (!tokenCurrent || !generationCurrent) {
                log.debug {
                    "BETA_MISSING_GAME_RECOVERY_DEADLINE_DEFERRED " +
                        "reason=${if (!tokenCurrent) "stale-deadline-token" else "stale-startup-generation"} " +
                        "token=$deadlineToken tokenCurrent=$tokenCurrent generationCurrent=$generationCurrent " +
                        "handoffAtMs=$handoffAtMs stateMissingSinceMs=${state.missingSinceMs} attempts=${state.attempts}"
                }
                return@arm
            }
            if (state.attempts > 0) {
                log.warn {
                    "BETA_MISSING_GAME_RECOVERY_DEADLINE_DEFERRED " +
                        "reason=restart-already-recorded handoffAtMs=$handoffAtMs " +
                        "stateMissingSinceMs=${state.missingSinceMs} attempts=${state.attempts} token=$deadlineToken"
                }
                betaMissingGameRecoveryDeadline.cancelIfCurrent(deadlineToken)
                return@arm
            }
            log.warn {
                "BETA_MISSING_GAME_RECOVERY_DEADLINE_REACHED " +
                    "handoffAtMs=$handoffAtMs thresholdMs=${LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS} " +
                    "acceptance=independent-deadline-watchdog"
            }
            // dispatchMissingGameRecovery performs the same final guardian,
            // pause, queue, process, and channel rechecks as the monitor path.
            dispatchMissingGameRecovery(recoveryGeneration, state, deadlineToken)
        }
        log.info {
            "BETA_MISSING_GAME_RECOVERY_DEADLINE_ARMED " +
                "handoffAtMs=$handoffAtMs dueAtMs=${handoffAtMs + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS} " +
                "token=$deadlineToken acceptance=independent-deadline-watchdog"
        }
    }

    private fun readCurrentGuardianRunState(now: Instant = Instant.now()): GuardianRunStateReader.Snapshot? {
        if (System.getProperty("hs.script.launch.source") != "shortcut") return null
        val process = ProcessHandle.current()
        val processStart = process.info().startInstant().orElse(null) ?: return null
        val deploymentId = System.getProperty("hs.script.deployment.id", "unknown")
            .replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return GuardianRunStateReader.read(
            path = System.getProperty("hs.script.guardian-state.path")
                ?.takeIf(String::isNotBlank)
                ?.let(Path::of)
                ?: Path.of(LOG_PATH, "guardian-state.json"),
            expectedPid = process.pid(),
            expectedStartTime = processStart,
            expectedDeploymentId = deploymentId,
            now = now,
        )
    }

    internal fun shouldDeferStartupFailureRecovery(
        startupChainActive: Boolean,
        exactApplicationErrorDialogPresent: Boolean,
    ): Boolean = startupChainActive && !exactApplicationErrorDialogPresent

    internal fun probeGameAliveForMissingRecovery(probe: () -> Boolean): Boolean =
        runCatching { probe() }.getOrElse { error ->
            log.warn(error) {
                "BETA_MISSING_GAME_RECOVERY_GAME_ALIVE_PROBE_FAILED failClosed=true dispatch=false"
            }
            true
        }

    /**
     * An application-error dialog is actionable only with a current game PID.
     * Keep the no-client monitor independent of unbounded native window
     * enumeration, while retaining the exact dialog probe for a live client.
     */
    internal fun probeApplicationErrorDialog(
        gamePid: Long?,
        probe: () -> BetaStartupFailureRecoveryPolicy.DialogEvidence?,
    ): BetaStartupFailureRecoveryPolicy.DialogEvidence? =
        if (gamePid == null) null else probe()

    private fun logStartupFailureDecision(
        decision: BetaStartupFailureRecoveryPolicy.Decision,
        pid: Long?,
        powerLogCurrent: Boolean,
        powerLogLength: Long,
        dialog: BetaStartupFailureRecoveryPolicy.DialogEvidence?,
    ) {
        val write = {
            "${if (decision.escalated) "BETA_STARTUP_RECOVERY_ESCALATED" else "BETA_STARTUP_RECOVERY"} " +
                "action=${decision.action} reason=${decision.reason} " +
                "attempt=${decision.attempt} retryDelayMs=${decision.retryDelayMs} " +
                "gamePid=${pid ?: "none"} powerLogCurrent=$powerLogCurrent powerLogLength=$powerLogLength " +
                "applicationErrorDialog=${dialog?.hwnd ?: "none"} " +
                "dialogHostPid=${dialog?.hostPid ?: "none"} dialogOwnerPid=${dialog?.ownerPid ?: "none"} " +
                "watchdog=RETAINED betaContinues=${decision.escalated} pause=${PauseStatus.isPause}"
        }
        when {
            decision.escalated -> log.error { write() }
            decision.action == BetaStartupFailureRecoveryPolicy.Action.WAIT -> log.debug { write() }
            else -> log.warn { write() }
        }
    }

    private fun dispatchStartupFailureRecovery(
        recoveryGeneration: Long,
        decision: BetaStartupFailureRecoveryPolicy.Decision,
        currentPid: Long?,
    ) {
        if (!startupFailureDispatchInFlight.compareAndSet(false, true)) return
        EXTRA_THREAD_POOL.execute {
            try {
                val terminalState = WarEx.war.currentPhase == WarPhaseEnum.GAME_OVER ||
                    GameUtil.isTerminalGameState()
                val liveMatch = WarEx.inWar || WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD
                val allowsPersistentDialog = decision.reason in setOf(
                    "persistent-application-error-dialog-close",
                    "persistent-application-error-dialog-hard-restart",
                    "application-error-dialog-escalated-retry",
                )
                val exactDialogStillConfirmed = decision.currentApplicationErrorDialogHwnd?.let { hwnd ->
                    isCurrentApplicationErrorDialogConfirmed(currentPid, hwnd, allowsPersistentDialog)
                } == true
                if (!isStartupFailureGenerationCurrent(recoveryGeneration) || !WorkTimeListener.working ||
                    PauseStatus.isPause || BetaStartupFailureRecoveryDispatch.shouldBlockForGameState(
                        terminalState = terminalState,
                        liveMatch = liveMatch,
                        currentApplicationErrorDialogConfirmed = exactDialogStillConfirmed,
                    )
                ) return@execute
                val result = BetaStartupFailureRecoveryDispatch.dispatch(
                    action = decision.action,
                    rebindWindow = {
                        val rebound = runCatching { GameUtil.findGameHWND() }.getOrNull()
                        val verified = rebound != null && GameUtil.isVerifiedCurrentGameWindow(rebound)
                        if (verified) {
                            ScriptStatus.gameHWND = rebound
                        }
                        log.warn {
                            "BETA_STARTUP_RECOVERY_APPLIED action=REBIND_WINDOW result=" +
                                "${if (verified) "BOUND" else "NOT_FOUND_OR_UNVERIFIED"} " +
                                "pid=${currentPid ?: "none"} hwnd=${rebound ?: "none"}"
                        }
                        verified
                    },
                    restartClient = {
                        val evidence = if (decision.reason == "hearthstone-application-error-dialog") {
                            UnknownStateScreenshot.capture(
                                category = UnknownStateScreenshot.CATEGORY_SCREEN_RECOVERY_UNRESOLVED,
                                trigger = "beta-application-error-dialog",
                                state = "pid=${currentPid ?: "none"}",
                                phase = "beta-startup-failure-recovery",
                                label = "hearthstone-application-error-dialog",
                            )
                        } else {
                            null
                        }
                        val message = "BETA_STARTUP_RECOVERY_APPLIED action=RESTART_CLIENT " +
                            "reason=${decision.reason} attempt=${decision.attempt} " +
                            "evidence=${evidence?.file?.absolutePath ?: "none"}"
                        if (decision.escalated) log.warn { message } else log.error { message }
                        Core.restart(sync = true)
                        startStarterChainForRecovery(recoveryGeneration, decision)
                    },
                    restartStarterChain = {
                        startStarterChainForRecovery(recoveryGeneration, decision)
                    },
                    dismissPersistentDialog = {
                        val hwnd = decision.currentApplicationErrorDialogHwnd
                        val confirmed = hwnd != null && isCurrentApplicationErrorDialogConfirmed(
                            currentPid = currentPid,
                            expectedHwnd = hwnd,
                            allowDialogFromPreviousGameProcess = true,
                        )
                        val dismissed = confirmed &&
                            WindowsApplicationErrorDialogProbe.dismissExactBreakpointDialog(hwnd!!)
                        log.info {
                            "BETA_STARTUP_RECOVERY_DIALOG_CLOSE result=${if (dismissed) "VERIFIED_CLOSED" else "STILL_PRESENT_OR_UNVERIFIED"} " +
                                "dialog=${hwnd ?: "none"} pid=${currentPid ?: "none"}"
                        }
                        dismissed
                    },
                )
                if (result != BetaStartupFailureRecoveryDispatch.Result.NO_ACTION) {
                    log.info {
                        "BETA_STARTUP_RECOVERY_DISPATCH_RESULT result=$result " +
                            "action=${decision.action} attempt=${decision.attempt} " +
                            "watchdog=RETAINED pause=${PauseStatus.isPause}"
                    }
                }
            } catch (error: Throwable) {
                log.error(error) {
                    "BETA_STARTUP_RECOVERY_DISPATCH_FAILED action=${decision.action} " +
                        "attempt=${decision.attempt} retryDelayMs=${decision.retryDelayMs} " +
                        "watchdog=RETAINED"
                }
            } finally {
                startupFailureDispatchInFlight.set(false)
            }
        }
    }

    private fun isCurrentApplicationErrorDialogConfirmed(
        currentPid: Long?,
        expectedHwnd: Long,
        allowDialogFromPreviousGameProcess: Boolean = false,
    ): Boolean {
        if (currentPid == null) return false
        val process = ProcessHandle.of(currentPid).orElse(null) ?: return false
        if (!process.isAlive) return false
        val processStartedAt = process.info().startInstant().orElse(null)?.toEpochMilli() ?: return false
        val dialog = WindowsApplicationErrorDialogProbe.detect()?.asPolicyEvidence() ?: return false
        if (dialog.hwnd != expectedHwnd ||
            (!allowDialogFromPreviousGameProcess && dialog.firstSeenAtMs < processStartedAt) ||
            System.currentTimeMillis() - dialog.firstSeenAtMs <
            BetaStartupFailureRecoveryPolicy.APPLICATION_ERROR_CONFIRMATION_MS
        ) return false
        val gameHwnd = ScriptStatus.gameHWND ?: return false
        return runCatching { GameUtil.isVerifiedCurrentGameWindow(gameHwnd, currentPid) }.getOrDefault(false)
    }

    private fun startStarterChainForRecovery(
        recoveryGeneration: Long,
        decision: BetaStartupFailureRecoveryPolicy.Decision,
    ) {
        if (!isStartupFailureGenerationCurrent(recoveryGeneration)) return
        log.error {
            "BETA_STARTUP_RECOVERY_APPLIED action=RESTART_STARTER_CHAIN " +
                "reason=${decision.reason} attempt=${decision.attempt} " +
                "retryDelayMs=${decision.retryDelayMs} watchdog=RETAINED pause=${PauseStatus.isPause}"
        }
        NoProgressRecoveryDispatch.restartToStartup(
            recoverModeToStartup = {
                Mode.recover(ModeEnum.STARTUP, "beta-startup-${decision.reason}", enterStrategy = false)
            },
            startConfiguredStarterChain = {
                if (isStartupFailureGenerationCurrent(recoveryGeneration)) StarterConfig.starter.start()
            },
        )
    }

    fun markStartupRequested(reason: String, now: Long) {
        // The Beta startup-failure monitor is always on, while the screen
        // recovery extensions are an independent user setting.  A completed
        // Core restart must therefore re-arm missing-game generation
        // accounting even when the optional screen extensions are disabled;
        // otherwise the next monitor tick observes the previous generation's
        // attempt budget and reports EXHAUSTED immediately.
        val exactBetaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta"
        val optionalExtensionsEnabled = ScreenRecoveryRuntime.isEnabled()
        if (exactBetaChannel || optionalExtensionsEnabled) {
            synchronized(missingGameRecoveryAccountingLock) {
                if (exactBetaChannel) betaMissingGameRecoveryDeadline.cancel()
                missingGameRecoveryState = BetaMissingGameGenerationAccounting.markStartupRequested(
                    exactBetaChannel = exactBetaChannel,
                )
                missingGameExhaustionNotified = false
            }
        }
        // Preserve the original optional-extension semantics for RC and other
        // callers: only exact Beta generation accounting is always-on. The
        // activity tracker and grace window remain optional.
        if (!optionalExtensionsEnabled) {
            if (exactBetaChannel) {
                // A handoff window can have been recorded while optional
                // extensions were enabled and then survive a runtime toggle.
                // It must not defer the always-on Beta missing-game monitor
                // until the tracker's 300-second continuous-activity cap.
                startupHandoffActivity.reset()
                LifecycleTrace.mark(
                    "startup-recovery-generation-rearmed reason=$reason " +
                        "optionalExtensionsEnabled=false"
                )
            }
            return
        }
        startupHandoffActivity.reset()
        startupRecoveryGraceUntil = now + STARTUP_RECOVERY_GRACE_MS
        LifecycleTrace.mark(
            "startup-recovery-generation-rearmed reason=$reason " +
                "until=$startupRecoveryGraceUntil optionalExtensionsEnabled=true"
        )
    }

    /** Test seam for the always-on startup-generation accounting boundary. */
    internal fun missingGameRecoveryStateForTest(): LiveMissingGameRecoveryPolicy.State =
        synchronized(missingGameRecoveryAccountingLock) { missingGameRecoveryState }

    /** Test seam for the monitor's pre-transport missing-process observation. */
    internal fun recordMissingGameRecoveryObservationForTest(nowMs: Long) {
        synchronized(missingGameRecoveryAccountingLock) {
            val current = missingGameRecoveryState
            missingGameRecoveryState = current.copy(
                missingSinceMs = current.missingSinceMs.takeIf { it > 0L } ?: nowMs,
            )
        }
    }

    /** Production-state seam for the monitor/guardian interleaving regression. */
    internal fun commitMissingGameRecoveryEvaluationForTest(
        previousState: LiveMissingGameRecoveryPolicy.State,
        evaluation: LiveMissingGameRecoveryPolicy.Evaluation,
        exactBetaChannel: Boolean,
    ): LiveMissingGameRecoveryPolicy.State = commitMissingGameRecoveryEvaluation(
        previousState = previousState,
        evaluation = evaluation,
        exactBetaChannel = exactBetaChannel,
    )

    /** Production-consumer seam for verifying handoff deadline arming. */
    internal fun acceptMissingGameRecoveryHandoffForTest(nowMs: Long): Boolean =
        acceptMissingGameRecoveryHandoff(nowMs)

    /** Production callback seam: the accepted handoff owns the due-time baseline. */
    internal fun normalizeMissingGameRecoveryDeadlineBaselineForTest(
        state: LiveMissingGameRecoveryPolicy.State,
        handoffAtMs: Long,
    ): LiveMissingGameRecoveryPolicy.State = normalizeMissingGameRecoveryDeadlineBaseline(state, handoffAtMs)

    private fun normalizeMissingGameRecoveryDeadlineBaseline(
        state: LiveMissingGameRecoveryPolicy.State,
        handoffAtMs: Long,
    ): LiveMissingGameRecoveryPolicy.State = if (state.attempts == 0 && state.missingSinceMs != handoffAtMs) {
        log.debug {
            "BETA_MISSING_GAME_RECOVERY_DEADLINE_BASELINE_REBASED " +
                "handoffAtMs=$handoffAtMs priorMissingSinceMs=${state.missingSinceMs} attempts=${state.attempts} " +
                "reason=authoritative-handoff-deadline"
        }
        state.copy(missingSinceMs = handoffAtMs)
    } else {
        state
    }

    /** Production-consumer seam for stale startup-activity re-arm coverage. */
    internal fun startupHandoffActivityDefersForTest(now: Long): Boolean =
        startupHandoffActivity.shouldDeferNoProgress(
            StartupHandoffActivityTracker.Context(
                working = true,
                paused = false,
                automaticPause = false,
                recoveryPending = false,
                replaying = false,
                inWar = false,
                terminalState = false,
                screen = NoProgressWatchdog.ScreenExpectation.STARTUP,
                mode = "NONE",
                expectedMode = "NONE",
                gameProcessAlive = false,
                powerLogPath = null,
            ),
            now,
        )

    fun markStartupHandoffAttempt(reason: String, now: Long) {
        if (!ScreenRecoveryRuntime.isEnabled()) return
        startupHandoffActivity.recordAttempt(now)
        log.debug { "STARTUP_HANDOFF_ACTIVITY_SIGNAL reason=$reason acceptance=not-confirmed" }
    }

    fun startupRecoveryGraceRemainingMs(now: Long): Long =
        if (ScreenRecoveryRuntime.isEnabled()) (startupRecoveryGraceUntil - now).coerceAtLeast(0L) else 0L

    fun stopRecoveryCascade(rootCause: String) {
        if (!ScreenRecoveryRuntime.isEnabled()) return
        if (recoveryCascadeGuard.trip(rootCause)) {
            log.error {
                "RECOVERY_CASCADE_STOP rootCause=$rootCause " +
                    "followOn=screen-recovery,unknown-state-screenshot,platform-close-skipped " +
                    "action=SUPPRESS_UNTIL_RESUME"
            }
        }
    }

    fun recoveryCascadeSuppressed(): Boolean =
        ScreenRecoveryRuntime.isEnabled() && recoveryCascadeGuard.suppressWhilePaused(PauseStatus.isPause)

    internal fun shouldObserveNoProgress(
        working: Boolean,
        automaticPause: Boolean,
        replaying: Boolean,
        paused: Boolean,
        recoveryPending: Boolean,
    ): Boolean = (working || automaticPause) && !replaying &&
        (!paused || automaticPause || recoveryPending)

    fun recordForegroundFailure(target: String, actual: String?) {
        if (!ScreenRecoveryRuntime.isEnabled()) return
        val count = foregroundFailureCount.incrementAndGet()
        log.warn {
            "NO_PROGRESS_FOREGROUND_FAILURE count=$count target=$target " +
                "actual=${actual ?: "unknown"} dispatch=false"
        }
        if (count >= NoProgressWatchdog.DEFAULT_FOREGROUND_FAILURE_THRESHOLD &&
            foregroundRecoveryPending.compareAndSet(false, true)
        ) {
            log.error {
                "NO_PROGRESS_FOREGROUND_RECOVERY_PENDING count=$count " +
                    "reason=foreground-mismatch-persistent action=CANCEL_UNSAFE_TASKS_AND_RECOVER_NO_PAUSE"
            }
            AbstractModeStrategy.cancelAllTask()
        }
    }

    fun recordForegroundRecovered() {
        if (!ScreenRecoveryRuntime.isEnabled()) return
        if (foregroundFailureCount.getAndSet(0) > 0) {
            log.info { "NO_PROGRESS_FOREGROUND_RECOVERED dispatch=false" }
        }
    }

    fun requestActionRecovery(reason: String) {
        if (!ScreenRecoveryRuntime.isEnabled()) return
        log.error { "NO_PROGRESS_ACTION_RECOVERY_REQUESTED reason=$reason dispatch=false" }
        if (foregroundRecoveryPending.compareAndSet(false, true)) {
            AbstractModeStrategy.cancelAllTask()
        }
    }

    private fun isNoProgressMonitorCurrent(recoveryToken: Long?): Boolean =
        if (recoveryToken == null) {
            lifecycleStarted && BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta"
        } else {
            ScreenRecoveryRuntime.isCurrent(recoveryToken)
        }

    private fun noProgressWatchdogFor(recoveryToken: Long?): NoProgressWatchdog =
        if (recoveryToken == null) betaNoProgressWatchdog else legacyNoProgressWatchdog

    private fun detectNoProgress(recoveryToken: Long?) {
        if (!isNoProgressMonitorCurrent(recoveryToken)) return
        if (recoveryCascadeGuard.suppressWhilePaused(PauseStatus.isPause)) {
            noProgressWatchdogFor(recoveryToken).reset()
            noProgressBoundPid = null
            noProgressBoundPowerLogPath = null
            return
        }
        val recoveryPending = foregroundRecoveryPending.get()
        if (!shouldObserveNoProgress(
                working = WorkTimeListener.working,
                automaticPause = PauseStatus.isAutomaticPause,
                replaying = PowerLogListener.replayingExistingLog,
                paused = PauseStatus.isPause,
                recoveryPending = recoveryPending,
            )
        ) {
            noProgressWatchdogFor(recoveryToken).reset()
            noProgressBoundPid = null
            noProgressBoundPowerLogPath = null
            return
        }

        val now = System.currentTimeMillis()
        val liveGamePid = GameUtil.findGameProcessIdForDiagnostics()
        val latestPowerLog = GameUtil.getLatestLogDir()?.resolve(club.xiaojiawei.hsscript.consts.GAME_WAR_LOG_NAME)
        val processStartedAt = liveGamePid?.let { pid ->
            runCatching { GameUtil.findProcessStartedAtForDiagnostics(pid) }.getOrNull()
        }
        val latestPowerLogCurrentProcess = latestPowerLog?.let { candidate ->
            candidate.isFile && candidate.canRead() && PowerLogSessionBindingPolicy.isSessionFileForProcess(
                powerLogPath = candidate.absolutePath,
                gameLogsRoot = candidate.parentFile?.parent,
                lastModifiedMs = candidate.lastModified(),
                processStartedAtMs = processStartedAt,
            )
        } == true
        val latestPowerLogUsable = latestPowerLog?.let { candidate ->
            candidate.isFile && candidate.canRead() && PowerLogSessionBindingPolicy.isCurrentSession(
                powerLogPath = candidate.absolutePath,
                gameLogsRoot = candidate.parentFile?.parent,
                length = candidate.length(),
                lastModifiedMs = candidate.lastModified(),
                processStartedAtMs = processStartedAt,
            )
        } == true
        if (latestPowerLogCurrentProcess && PowerLogListener.logFile?.path() != latestPowerLog?.absolutePath) {
            val attached = runCatching { PowerLogListener.bindCurrentSessionIfAvailable() }.getOrDefault(false)
            log.info {
                "POWER_LOG_CURRENT_SESSION_BIND result=${when { !attached -> "PENDING"; (latestPowerLog?.length() ?: 0L) > 0L -> "BOUND"; else -> "ATTACHED_EMPTY" }} " +
                    "pid=${liveGamePid ?: "none"} path=${latestPowerLog?.absolutePath} " +
                    "length=${latestPowerLog?.length() ?: 0L}"
            }
        }
        val powerLog = PowerLogListener.logFile
        val powerLogPath = powerLog?.path()
        val powerLogPosition = powerLog?.getPosition() ?: Long.MIN_VALUE
        val powerLogLength = powerLog?.length() ?: 0L
        val powerLogAge = powerLogPath?.let { path ->
            runCatching { (now - java.io.File(path).lastModified()).coerceAtLeast(0L) }
                .getOrNull()
        } ?: Long.MAX_VALUE
        val currentPid = liveGamePid
        if (noProgressBoundPid == null && currentPid != null) noProgressBoundPid = currentPid
        if (noProgressBoundPowerLogPath == null && powerLogPath != null) {
            noProgressBoundPowerLogPath = powerLogPath
        }
        val needsVisualConfirmation = Mode.nextMode == ModeEnum.STARTUP || powerLog == null
        val visualObservation = if (needsVisualConfirmation && currentPid != null) {
            runCatching { ScreenStateRecovery.observeFreshScreenForWatchdog() }.getOrNull()
        } else null
        val (screen, screenConfirmed) = when {
            WarEx.war.currentPhase == WarPhaseEnum.GAME_OVER || GameUtil.isTerminalGameState() ->
                NoProgressWatchdog.ScreenExpectation.RESULT to true
            WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD ->
                NoProgressWatchdog.ScreenExpectation.MULLIGAN to true
            WarEx.inWar && !WarEx.war.isMyTurn -> NoProgressWatchdog.ScreenExpectation.OPPONENT_TURN to true
            WarEx.inWar && AbstractPhaseStrategy.dealing -> NoProgressWatchdog.ScreenExpectation.ANIMATION to true
            WarEx.inWar -> NoProgressWatchdog.ScreenExpectation.ACTIVE_GAMEPLAY to true
            visualObservation?.screen == "LOADING" -> NoProgressWatchdog.ScreenExpectation.STARTUP to true
            visualObservation?.screen in setOf(
                "HOME", "HOME_TASK_OVERLAY", "TOURNAMENT", "DECK_SELECTION", "MATCHMAKING", "COLLECTION", "GAME_MODE",
            ) -> NoProgressWatchdog.ScreenExpectation.MENU_OR_MATCHING to true
            visualObservation != null -> NoProgressWatchdog.ScreenExpectation.EXTERNAL_MODAL to true
            needsVisualConfirmation -> NoProgressWatchdog.ScreenExpectation.UNKNOWN to false
            else -> NoProgressWatchdog.ScreenExpectation.MENU_OR_MATCHING to true
        }
        val expectedMode = Mode.nextMode?.name ?: Mode.currMode?.name ?: "NONE"
        val startupActivityContext = StartupHandoffActivityTracker.Context(
            working = WorkTimeListener.working,
            paused = PauseStatus.isPause,
            automaticPause = PauseStatus.isAutomaticPause,
            recoveryPending = recoveryPending,
            replaying = PowerLogListener.replayingExistingLog,
            inWar = WarEx.inWar,
            terminalState = screen == NoProgressWatchdog.ScreenExpectation.RESULT,
            screen = screen,
            mode = Mode.currMode?.name ?: "NONE",
            expectedMode = expectedMode,
            gameProcessAlive = currentPid != null,
            powerLogPath = powerLogPath,
        )
        if (startupHandoffActivity.shouldDeferNoProgress(startupActivityContext, now)) {
            // Discard any old startup baseline while normal handoff retries are
            // being initiated. Once dispatch activity expires, the existing
            // bounded watchdog starts a fresh observation window.
            noProgressWatchdogFor(recoveryToken).reset()
            noProgressBoundPid = null
            noProgressBoundPowerLogPath = null
            log.debug {
                "NO_PROGRESS_DEFERRED reason=active-startup-handoff " +
                    "mode=${startupActivityContext.mode} expectedMode=${startupActivityContext.expectedMode} " +
                    "gamePid=none powerLog=none acceptance=not-confirmed"
            }
            return
        }
        val decision = noProgressWatchdogFor(recoveryToken).observe(
            NoProgressWatchdog.Snapshot(
                nowMs = now,
                mode = Mode.currMode?.name ?: "NONE",
                expectedMode = expectedMode,
                screen = screen,
                processAlive = currentPid != null,
                currentPid = currentPid,
                boundPid = noProgressBoundPid,
                windowPresent = ScriptStatus.gameHWND != null,
                foregroundMatches = foregroundFailureCount.get() == 0,
                foregroundFailureCount = foregroundFailureCount.get(),
                powerLogPath = powerLogPath,
                boundPowerLogPath = noProgressBoundPowerLogPath,
                powerLogPosition = powerLogPosition,
                powerLogLength = powerLogLength,
                powerLogAgeMs = powerLogAge,
                powerLogUsable = powerLog?.path()?.let { path ->
                    latestPowerLogUsable && File(path).absoluteFile.normalize() ==
                        latestPowerLog?.absoluteFile?.normalize()
                } == true,
                authoritativeLiveMatch = WarEx.inWar ||
                    WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
                screenConfirmed = screenConfirmed,
                verifiedTerminalEvidence = PowerLogListener.hasVerifiedCurrentGameTerminalOutcome(),
                activeMatchmakingEvidence = LifecycleTrace.hasRecentActiveMatchmakingScreen() ||
                    visualObservation?.screen == "MATCHMAKING",
                paddlexInitializing = runCatching {
                    OcrRuntime.currentProvider() == OcrProviderKind.PADDLEX &&
                        !PowerLogListener.replayingExistingLog && powerLogLength == 0L
                }.getOrDefault(false),
            ),
        )
        if (decision.action != NoProgressWatchdog.RecoveryAction.WAIT) {
            if (!isNoProgressMonitorCurrent(recoveryToken)) return
            val expectedMode = Mode.nextMode?.name ?: Mode.currMode?.name ?: "NONE"
            val mode = Mode.currMode?.name ?: "NONE"
            val logKey = listOf(currentPid, powerLogPath, expectedMode, mode, decision.action, decision.reason).joinToString("|")
            fun message(suppressedRepeats: Int) =
                "NO_PROGRESS_OBSERVED elapsedMs=${decision.elapsedNoProgressMs} " +
                    "expectedMode=$expectedMode mode=$mode pid=${currentPid ?: "none"} " +
                    "boundPid=${noProgressBoundPid ?: "none"} window=${ScriptStatus.gameHWND ?: "none"} " +
                    "powerLog=${powerLogPath ?: "none"} position=$powerLogPosition length=$powerLogLength " +
                    "ageMs=$powerLogAge screen=$screen action=${decision.action} reason=${decision.reason} " +
                    "suppressedRepeats=$suppressedRepeats"
            if (!DiagnosticLogChannelPolicy.betaNoiseReductionEnabled(BuildInfo.RELEASE_CHANNEL)) {
                log.warn { message(0) }
            } else {
                val logDecision = noProgressLogRateLimiter.observe(logKey)
                if (logDecision.emit) {
                    log.warn {
                        message(logDecision.suppressedSinceLastEmission)
                    }
                }
            }
        }
        if (isNoProgressMonitorCurrent(recoveryToken)) {
            applyNoProgressDecision(decision, currentPid, powerLogPath, recoveryToken)
        }
    }

    private fun applyNoProgressDecision(
        decision: NoProgressWatchdog.Decision,
        currentPid: Long?,
        powerLogPath: String?,
        recoveryToken: Long?,
    ) {
        if (!isNoProgressMonitorCurrent(recoveryToken)) return
        if (startupFailureMonitor?.isDone == false && decision.reason.contains("process-missing")) {
            log.info {
                "NO_PROGRESS_RECOVERY_DELEGATED reason=${decision.reason} " +
                    "owner=beta-startup-failure-monitor dispatch=false"
            }
            return
        }
        when (decision.action) {
            NoProgressWatchdog.RecoveryAction.WAIT,
            NoProgressWatchdog.RecoveryAction.WAIT_EXPECTED,
            NoProgressWatchdog.RecoveryAction.NOOP_RESULT,
            -> {
                if (decision.reason.contains("progress") || decision.reason.contains("after-recovery")) {
                    noProgressBoundPid = currentPid ?: noProgressBoundPid
                    noProgressBoundPowerLogPath = powerLogPath ?: noProgressBoundPowerLogPath
                    if (foregroundRecoveryPending.get() && decision.reason.contains("after-recovery")) {
                        foregroundRecoveryPending.set(false)
                        foregroundFailureCount.set(0)
                        if (PauseStatus.isPause) PauseStatus.isPause = false
                        log.info { "NO_PROGRESS_RECOVERY_CONFIRMED reason=${decision.reason} dispatch=false" }
                    }
                }
            }
            NoProgressWatchdog.RecoveryAction.DISMISS_EXTERNAL_MODAL -> {
                log.warn {
                    "NO_PROGRESS_RECOVERY attempt=${decision.recoveryAttempt} " +
                        "decision=DISMISS_EXTERNAL_MODAL reason=${decision.reason} dispatch=false"
                }
            }
            NoProgressWatchdog.RecoveryAction.REBIND -> {
                if (!isNoProgressMonitorCurrent(recoveryToken)) return
                log.warn {
                    "NO_PROGRESS_RECOVERY attempt=${decision.recoveryAttempt} " +
                        "decision=REBIND reason=${decision.reason} dispatch=false"
                }
                val rebound = runCatching { GameUtil.findGameHWND() }.getOrNull()
                if (rebound != null) {
                    ScriptStatus.gameHWND = rebound
                    log.info {
                        "NO_PROGRESS_REBOUND pid=${currentPid ?: "none"} hwnd=$rebound " +
                            "powerLog=${powerLogPath ?: "none"} dispatch=false"
                    }
                }
            }
            NoProgressWatchdog.RecoveryAction.RESTART -> {
                if (!isNoProgressMonitorCurrent(recoveryToken)) return
                if (BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta") {
                    dispatchBetaPowerLogNoProgressRecovery(
                        decision = decision,
                        expectedPid = currentPid,
                        expectedPowerLogPath = powerLogPath,
                    )
                } else {
                    log.error {
                        "NO_PROGRESS_RECOVERY attempt=${decision.recoveryAttempt} " +
                            "decision=RESTART reason=${decision.reason} dispatch=STARTER_CHAIN"
                    }
                    NoProgressRecoveryDispatch.restartToStartup(
                        recoverModeToStartup = {
                            Mode.recover(ModeEnum.STARTUP, "no-progress-${decision.reason}", enterStrategy = false)
                        },
                        startConfiguredStarterChain = {
                            StarterConfig.starter.start()
                            log.info { "NO_PROGRESS_STARTER_CHAIN_DISPATCHED reason=${decision.reason}" }
                        },
                    )
                }
            }
            NoProgressWatchdog.RecoveryAction.RECOVERY_RETRY_BACKOFF -> {
                log.warn {
                    "NO_PROGRESS_RECOVERY_RETRY_BACKOFF attempt=${decision.recoveryAttempt} " +
                        "reason=${decision.reason} watchdogRearmed=true scriptPaused=${PauseStatus.isPause} " +
                        "workerCancelled=false nextCycle=bounded-recovery"
                }
            }
        }
    }

    /**
     * Exact-Beta Power.log recovery uses the serialized Core watchdog path.
     * The policy is evaluated twice: once before entering the synchronous
     * restart primitive and again immediately before it, so a queue, pause,
     * PID/HWND, or current-session change cannot be converted into a kill.
     */
    private fun dispatchBetaPowerLogNoProgressRecovery(
        decision: NoProgressWatchdog.Decision,
        expectedPid: Long?,
        expectedPowerLogPath: String?,
    ) {
        if (!powerLogNoProgressRestartInFlight.compareAndSet(false, true)) {
            log.info {
                "BETA_POWER_LOG_NO_PROGRESS_RESTART_SUPPRESSED reason=restart-in-flight dispatch=false"
            }
            return
        }
        try {
            fun snapshot(): BetaPowerLogNoProgressRestartPolicy.Snapshot {
                val currentPid = GameUtil.findGameProcessIdForDiagnostics()
                val processStartedAt = currentPid?.let { pid ->
                    runCatching { GameUtil.findProcessStartedAtForDiagnostics(pid) }.getOrNull()
                }
                val boundLog = PowerLogListener.logFile
                val currentPath = boundLog?.path()
                val currentWindow = ScriptStatus.gameHWND
                val currentWindowVerified = currentPid != null && currentWindow != null &&
                    runCatching {
                        GameUtil.isVerifiedCurrentGameWindow(currentWindow, currentPid) &&
                            ProcessHandle.of(currentPid).orElse(null)?.isAlive == true
                    }.getOrDefault(false)
                val currentSession = boundLog?.let { logFile ->
                    val path = logFile.path()
                    val file = File(path)
                    file.isFile && file.canRead() &&
                        PowerLogSessionBindingPolicy.isCurrentSession(
                            powerLogPath = path,
                            gameLogsRoot = file.parentFile?.parent,
                            length = logFile.length(),
                            lastModifiedMs = file.lastModified(),
                            processStartedAtMs = processStartedAt,
                        )
                } == true
                val terminalState = WarEx.war.currentPhase == WarPhaseEnum.GAME_OVER ||
                    GameUtil.isTerminalGameState()
                val verifiedTerminalEvidence = PowerLogListener.hasVerifiedCurrentGameTerminalOutcome()
                return BetaPowerLogNoProgressRestartPolicy.Snapshot(
                    betaChannel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta",
                    working = WorkTimeListener.working,
                    paused = PauseStatus.isPause,
                    replaying = PowerLogListener.replayingExistingLog,
                    activeMatchmaking = powerLogQueueVeto(
                        currentSessionProof = WarEx.inWar || verifiedTerminalEvidence,
                        recentMatchmakingScreen = LifecycleTrace.hasRecentActiveMatchmakingScreen(),
                        activeMatchmakingEntryGuard = LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(),
                        recentMatchmakingIntent = LifecycleTrace.hasRecentMatchmakingInputIntent(),
                    ),
                    mandatoryRankSurrenderPending = MandatoryRankSurrenderGuard.isPending(),
                    mulligan = WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
                    currentPid = currentPid,
                    expectedPid = expectedPid,
                    currentWindowVerified = currentWindowVerified,
                    powerLogCurrentSession = currentSession,
                    currentPowerLogPath = currentPath,
                    expectedPowerLogPath = expectedPowerLogPath,
                    inWar = WarEx.inWar,
                    terminalState = terminalState,
                    verifiedTerminalEvidence = verifiedTerminalEvidence,
                )
            }

            val initial = snapshot()
            val initialRejection = BetaPowerLogNoProgressRestartPolicy.rejectionReason(initial)
            if (initialRejection != null) {
                log.info {
                    "BETA_POWER_LOG_NO_PROGRESS_RESTART_DEFERRED reason=$initialRejection " +
                        "decisionReason=${decision.reason} dispatch=false"
                }
                return
            }
            val final = snapshot()
            val finalRejection = BetaPowerLogNoProgressRestartPolicy.rejectionReason(final)
            if (finalRejection != null) {
                log.info {
                    "BETA_POWER_LOG_NO_PROGRESS_RESTART_DEFERRED reason=$finalRejection " +
                        "decisionReason=${decision.reason} dispatch=false"
                }
                return
            }

            val clientTerminationObserved = AtomicBoolean(false)
            log.error {
                "BETA_POWER_LOG_NO_PROGRESS_RESTART_AUTHORIZED " +
                    "elapsedMs=${decision.elapsedNoProgressMs} reason=${decision.reason} " +
                    "pid=${final.currentPid} powerLog=${final.currentPowerLogPath} " +
                    "terminal=${final.terminalState} action=CORE_IDLE_WATCHDOG_RESTART_NO_INPUT_NO_PAUSE"
            }
            Core.restartFromIdleWatchdog(
                sync = true,
                afterClientTerminated = { clientTerminationObserved.set(true) },
            )
            if (clientTerminationObserved.get()) {
                betaNoProgressWatchdog.reset()
                noProgressBoundPid = null
                noProgressBoundPowerLogPath = null
                log.info {
                    "BETA_POWER_LOG_NO_PROGRESS_RESTART_ACCEPTED " +
                        "acceptance=core-force-close-completed pid=${final.currentPid}"
                }
            } else {
                log.warn {
                    "BETA_POWER_LOG_NO_PROGRESS_RESTART_SUPPRESSED " +
                        "reason=core-restart-not-accepted dispatch=false"
                }
            }
        } catch (error: Throwable) {
            log.error(error) {
                "BETA_POWER_LOG_NO_PROGRESS_RESTART_FAILED watchdog=RETAINED dispatch=false"
            }
        } finally {
            powerLogNoProgressRestartInFlight.set(false)
        }
    }

    internal fun powerLogNoProgressRestartRejectionForTest(
        snapshot: BetaPowerLogNoProgressRestartPolicy.Snapshot,
    ): String? = BetaPowerLogNoProgressRestartPolicy.rejectionReason(snapshot)

    private fun powerLogQueueVeto(
        currentSessionProof: Boolean,
        recentMatchmakingScreen: Boolean,
        activeMatchmakingEntryGuard: Boolean,
        recentMatchmakingIntent: Boolean,
    ): Boolean = !currentSessionProof &&
        (recentMatchmakingScreen || activeMatchmakingEntryGuard || recentMatchmakingIntent)

    internal fun powerLogQueueVetoForTest(
        currentSessionProof: Boolean,
        recentMatchmakingScreen: Boolean,
        activeMatchmakingEntryGuard: Boolean,
        recentMatchmakingIntent: Boolean,
    ): Boolean = powerLogQueueVeto(
        currentSessionProof = currentSessionProof,
        recentMatchmakingScreen = recentMatchmakingScreen,
        activeMatchmakingEntryGuard = activeMatchmakingEntryGuard,
        recentMatchmakingIntent = recentMatchmakingIntent,
    )
}

