package club.xiaojiawei.hsscript.status

import java.time.Instant
import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.utils.ConfigUtil
import club.xiaojiawei.hsscript.starter.StartupHandoffGeneration
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.config.EXTRA_THREAD_POOL
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LifecycleTraceTest {

    private val originalRecoveryEnabled = ConfigUtil.getBoolean(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED)

    @AfterTest
    fun restoreRecoverySetting() {
        ConfigUtil.putBoolean(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED, originalRecoveryEnabled, store = false)
    }

    @Test
    fun automaticPauseStartupRemainsObservableButManualPauseDoesNot() {
        assertEquals(
            true,
            BetaScreenRecoveryService.shouldObserveNoProgress(
                working = false,
                automaticPause = true,
                replaying = false,
                paused = true,
                recoveryPending = false,
            ),
        )
        assertEquals(
            false,
            BetaScreenRecoveryService.shouldObserveNoProgress(
                working = false,
                automaticPause = false,
                replaying = false,
                paused = true,
                recoveryPending = false,
            ),
        )
    }

    @Test
    fun startupRecoveryGenerationRearmsEvenWhenOptionalExtensionsAreDisabled() {
        val now = 1_000_000L
        ConfigUtil.putBoolean(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED, false, store = false)
        BetaScreenRecoveryService.onFeatureChanged(false)

        BetaScreenRecoveryService.markStartupRequested("offline-test", now)

        val generation = BetaScreenRecoveryService.missingGameRecoveryStateForTest()
        assertEquals(0, generation.attempts)
        assertEquals(
            BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta",
            generation.initialHandoffPending,
            "only exact Beta must re-arm missing-game generation accounting when optional extensions are off",
        )
    }

    @Test
    fun betaGenerationRearmClearsStaleOptionalStartupActivityWhenExtensionsAreDisabled() {
        val now = 2_000_000L
        ConfigUtil.putBoolean(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED, true, store = false)
        BetaScreenRecoveryService.onFeatureChanged(true)
        BetaScreenRecoveryService.markStartupHandoffAttempt("stale-before-toggle", now)
        assertTrue(
            BetaScreenRecoveryService.startupHandoffActivityDefersForTest(now + 1),
            "the test must first establish an active startup-handoff window",
        )

        ConfigUtil.putBoolean(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED, false, store = false)
        BetaScreenRecoveryService.onFeatureChanged(false)
        BetaScreenRecoveryService.markStartupRequested("beta-missing-game-restart", now + 2)

        assertFalse(
            BetaScreenRecoveryService.startupHandoffActivityDefersForTest(now + 3),
            "an optional activity window must not defer exact-Beta missing-game recovery after re-arm",
        )
    }

    @Test
    fun freshStartupHandoffActivityCannotDeferBetaRecoveryPastMissingGameGrace() {
        val now = 3_000_000L
        ConfigUtil.putBoolean(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED, true, store = false)
        BetaScreenRecoveryService.onFeatureChanged(true)
        BetaScreenRecoveryService.markStartupRequested("beta-generation-start", now)
        repeat(4) { attempt ->
            BetaScreenRecoveryService.markStartupHandoffAttempt(
                "fresh-starter-retry-$attempt",
                now + 1 + attempt * 30_000L,
            )
        }

        val startupChainActive = BetaScreenRecoveryService.startupHandoffActivityDefersForTest(now + 90_002L)
        assertTrue(startupChainActive, "the production tracker must observe the fresh handoff retry")

        fun evaluate(missingSinceMs: Long, nowMs: Long) = LiveMissingGameRecoveryPolicy.evaluate(
            LiveMissingGameRecoveryPolicy.State(missingSinceMs = missingSinceMs),
            LiveMissingGameRecoveryPolicy.Evidence(
                identityMatches = true,
                heartbeatAgeMs = 1_000L,
                runningIntent = true,
                working = true,
                paused = false,
                gameAlive = false,
                activeGame = false,
                activeMatchmaking = false,
                terminalState = false,
                startupChainActive = startupChainActive,
                nowMs = nowMs,
            ),
            maxStarterChainAttempts = LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS,
            allowStartupChainRecoveryAfterMissingGrace = true,
        )

        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.WAIT_STARTUP_CHAIN,
            evaluate(
                now - LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS + 1L,
                now,
            ).decision,
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            evaluate(
                now - LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS,
                now,
            ).decision,
            "a fresh starter retry must not recreate the five-minute deferment after 120000ms",
        )

        // Leave the shared production tracker clean for the remaining tests.
        BetaScreenRecoveryService.markStartupRequested("test-cleanup", now + 3)
    }

    @Test
    fun startupRecoveryGraceDefersOptionalRecoveryOnlyDuringTheGraceWindow() {
        val now = 1_000_000L
        ConfigUtil.putBoolean(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED, true, store = false)

        BetaScreenRecoveryService.markStartupRequested("offline-test", now)

        assertEquals(3_000L, BetaScreenRecoveryService.startupRecoveryGraceRemainingMs(now))
        assertEquals(0L, BetaScreenRecoveryService.startupRecoveryGraceRemainingMs(now + 3_000L))
        assertEquals(0L, BetaScreenRecoveryService.startupRecoveryGraceRemainingMs(now + 30_000L))
    }

    @Test
    fun lifecycleStartSchedulesTheAlwaysOnBetaFailureMonitorWithOptionalExtensionsDisabled() {
        assertTrue(BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL))
        ConfigUtil.putBoolean(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED, false, store = false)
        BetaScreenRecoveryService.onFeatureChanged(false)
        LifecycleTrace.stop("offline-test-setup")

        try {
            LifecycleTrace.start()
            assertTrue(
                BetaScreenRecoveryService.startupFailureMonitorScheduledForTest(),
                "normal LifecycleTrace.start must schedule the Beta startup-failure monitor even when optional extensions are off",
            )
        } finally {
            LifecycleTrace.stop("offline-test-cleanup")
        }
    }

    @Test
    fun betaMissingGameFinalDispatchUsesAnExecutorIndependentOfScreenRecoveryPool() {
        assertTrue(
            BetaScreenRecoveryService.missingGameRecoveryDispatchExecutorIsolatedForTest(),
            "the async missing-game final gate must not queue behind OCR/screen-recovery work",
        )
        assertFalse(
            BetaScreenRecoveryService.missingGameRecoveryDispatchUsesDedicatedExecutorForTest("release-candidate"),
            "Release Candidate must retain the prior shared-pool dispatch behavior",
        )
    }

    @Test
    fun betaMissingGameContinuationRunsWhileSharedPoolIsSaturatedButRcRemainsQueued() {
        val sharedPoolBlockersStarted = CountDownLatch(EXTRA_THREAD_POOL.corePoolSize)
        val releaseSharedPool = CountDownLatch(1)
        val betaContinuationReached = CountDownLatch(1)
        val rcContinuationReached = CountDownLatch(1)

        try {
            repeat(EXTRA_THREAD_POOL.corePoolSize) {
                EXTRA_THREAD_POOL.execute {
                    sharedPoolBlockersStarted.countDown()
                    releaseSharedPool.await()
                }
            }
            assertTrue(
                sharedPoolBlockersStarted.await(5, TimeUnit.SECONDS),
                "the shared OCR/screen-recovery pool must be saturated before dispatch is submitted",
            )

            BetaScreenRecoveryService.submitMissingGameRecoveryContinuationForTest("beta") {
                betaContinuationReached.countDown()
            }
            BetaScreenRecoveryService.submitMissingGameRecoveryContinuationForTest("release-candidate") {
                rcContinuationReached.countDown()
            }

            assertTrue(
                betaContinuationReached.await(1, TimeUnit.SECONDS),
                "Beta final-gate continuation must progress independently of shared-pool saturation",
            )
            assertFalse(
                rcContinuationReached.await(100, TimeUnit.MILLISECONDS),
                "RC continuation must remain queued behind the shared pool",
            )
        } finally {
            releaseSharedPool.countDown()
        }

        assertTrue(
            rcContinuationReached.await(2, TimeUnit.SECONDS),
            "RC continuation must run after the shared pool is released",
        )
    }

    @Test
    fun betaStartupFailureMonitorRunsWhileSharedPoolIsSaturatedButRcRemainsQueued() {
        assertTrue(
            BetaScreenRecoveryService.startupFailureMonitorUsesDedicatedExecutorForTest("beta"),
            "the Beta startup-failure clock must use its dedicated scheduler",
        )
        assertFalse(
            BetaScreenRecoveryService.startupFailureMonitorUsesDedicatedExecutorForTest("release-candidate"),
            "Release Candidate must retain the shared startup-monitor scheduler",
        )

        val sharedPoolBlockersStarted = CountDownLatch(EXTRA_THREAD_POOL.corePoolSize)
        val releaseSharedPool = CountDownLatch(1)
        val betaMonitorReached = CountDownLatch(1)
        val rcMonitorReached = CountDownLatch(1)
        var betaProbe: java.util.concurrent.ScheduledFuture<*>? = null
        var rcProbe: java.util.concurrent.ScheduledFuture<*>? = null

        try {
            repeat(EXTRA_THREAD_POOL.corePoolSize) {
                EXTRA_THREAD_POOL.execute {
                    sharedPoolBlockersStarted.countDown()
                    releaseSharedPool.await()
                }
            }
            assertTrue(
                sharedPoolBlockersStarted.await(5, TimeUnit.SECONDS),
                "the shared OCR/screen-recovery pool must be saturated before monitor scheduling is tested",
            )

            betaProbe = BetaScreenRecoveryService.scheduleStartupFailureMonitorProbeForTest("beta") {
                betaMonitorReached.countDown()
            }
            rcProbe = BetaScreenRecoveryService.scheduleStartupFailureMonitorProbeForTest("release-candidate") {
                rcMonitorReached.countDown()
            }

            assertTrue(
                betaMonitorReached.await(1, TimeUnit.SECONDS),
                "Beta startup-failure observation must not lose its 10-second recovery clock to shared-pool saturation",
            )
            assertFalse(
                rcMonitorReached.await(100, TimeUnit.MILLISECONDS),
                "RC startup-failure observation must remain queued behind the shared pool",
            )
        } finally {
            betaProbe?.cancel(false)
            releaseSharedPool.countDown()
        }

        assertTrue(
            rcMonitorReached.await(2, TimeUnit.SECONDS),
            "RC startup-failure observation must run after the shared pool is released",
        )
        rcProbe?.cancel(false)
    }

    @Test
    fun betaMissingGameDeadlineUsesIndependentSchedulerAndRcDoesNotArmIt() {
        assertTrue(
            BetaScreenRecoveryService.missingGameRecoveryDeadlineUsesDedicatedExecutorForTest("beta"),
            "Beta's handoff deadline must not share the OCR/screen pool",
        )
        assertFalse(
            BetaScreenRecoveryService.missingGameRecoveryDeadlineUsesDedicatedExecutorForTest("release-candidate"),
            "Release Candidate must not use the Beta missing-game deadline lane",
        )
    }

    @Test
    fun productionBetaHandoffArmsDeadlineAndNextGenerationCancelsTheOldOne() {
        val now = System.currentTimeMillis()
        ConfigUtil.putBoolean(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED, false, store = false)
        BetaScreenRecoveryService.onFeatureChanged(false)
        BetaScreenRecoveryService.markStartupRequested("deadline-test", now)

        assertTrue(BetaScreenRecoveryService.acceptMissingGameRecoveryHandoffForTest(now))
        assertTrue(
            BetaScreenRecoveryService.missingGameRecoveryDeadlineScheduledForTest(),
            "the production Beta handoff callback must arm an independent deadline",
        )

        BetaScreenRecoveryService.markStartupRequested("deadline-test-next-generation", now + 1)
        assertFalse(
            BetaScreenRecoveryService.missingGameRecoveryDeadlineScheduledForTest(),
            "a completed restart must cancel the prior generation deadline before re-arm",
        )
    }

    @Test
    fun missingGameDeadlineSurvivesAnIndependentBlockedObservationAndCanBeCancelled() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val observation = Executors.newSingleThreadExecutor()
        val observationBlock = CountDownLatch(1)
        val oldDeadlineReached = CountDownLatch(1)
        val freshDeadlineReached = CountDownLatch(1)
        val deadline = BetaMissingGameRecoveryDeadline(
            scheduler = scheduler,
            graceMs = 60L,
            retryMs = 10L,
        )
        try {
            observation.execute { observationBlock.await() }
            deadline.arm(handoffAtMs = 1_000L, nowMs = 1_000L) {
                oldDeadlineReached.countDown()
            }
            assertFalse(
                oldDeadlineReached.await(10, TimeUnit.MILLISECONDS),
                "the independent deadline must not fire before its grace interval",
            )
            assertTrue(
                oldDeadlineReached.await(1, TimeUnit.SECONDS),
                "the deadline must progress while an unrelated observation is blocked",
            )

            deadline.arm(handoffAtMs = 2_000L, nowMs = 2_000L) {
                freshDeadlineReached.countDown()
            }
            deadline.cancel()
            assertFalse(
                freshDeadlineReached.await(120, TimeUnit.MILLISECONDS),
                "cancelling a generation must prevent its pending deadline callback",
            )
        } finally {
            observationBlock.countDown()
            deadline.cancel()
            observation.shutdownNow()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun queuedOldStarterRetryCannotTransportAfterBetaRestartInvalidatesItsGeneration() {
        val generation = StartupHandoffGeneration()
        val oldGeneration = generation.begin()
        var transportCount = 0

        generation.invalidate()
        generation.ifCurrent(oldGeneration) { transportCount++ }

        val freshGeneration = generation.begin()
        generation.ifCurrent(freshGeneration) { transportCount++ }

        assertEquals(1, transportCount, "only the fresh generation may transport after restart")
        assertFalse(
            generation.isCurrent(oldGeneration),
            "the queued retry must remain stale after the Beta restart boundary",
        )
        assertTrue(generation.isCurrent(freshGeneration))
    }

    @Test
    fun noClientRecoveryDoesNotInvokeUncorrelatedNativeDialogProbe() {
        var probeCalls = 0
        assertNull(
            BetaScreenRecoveryService.probeApplicationErrorDialog(null) {
                probeCalls++
                error("the no-client path must not enumerate native dialogs")
            },
        )
        assertEquals(0, probeCalls)

        assertNull(
            BetaScreenRecoveryService.probeApplicationErrorDialog(42L) {
                probeCalls++
                null
            },
        )
        assertEquals(1, probeCalls, "a current game PID retains the exact dialog probe")

        assertFailsWith<IllegalStateException> {
            BetaScreenRecoveryService.probeApplicationErrorDialog(42L) {
                probeCalls++
                error("live-client probe failure must reach the monitor boundary")
            }
        }
        assertEquals(2, probeCalls)
    }

    @Test
    fun fixedDelayMonitorProbeSurvivesObservationFailure() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        val attempts = AtomicInteger(0)
        val secondAttemptReached = CountDownLatch(1)
        val future = executor.scheduleWithFixedDelay(
            {
                BetaScreenRecoveryService.runRetainedMonitorProbeForTest {
                    if (attempts.incrementAndGet() == 1) {
                        throw IllegalStateException("synthetic observation failure")
                    }
                    secondAttemptReached.countDown()
                }
            },
            0L,
            5L,
            TimeUnit.MILLISECONDS,
        )
        try {
            assertTrue(
                secondAttemptReached.await(1, TimeUnit.SECONDS),
                "the fixed-delay callback must be retained after the first observation throws",
            )
            assertTrue(attempts.get() >= 2)
            assertFalse(future.isDone, "the scheduler task must remain active after a probe failure")
        } finally {
            future.cancel(true)
            executor.shutdownNow()
        }
    }

    @Test
    fun hardCapStoppedGuardianStateRequiresMatchingLineageAndDeployment() {
        val processStart = Instant.parse("2026-11-02T16:00:00Z")
        val guardian = """
            {"intent":"STOPPED","hardCapRunId":"run-1","pid":4242,
             "processStartTimeUtc":"$processStart","deploymentId":"beta-v746"}
        """.trimIndent().replace("\n", "")

        assertTrue(
            LifecycleTrace.hardCapStoppedGuardianStateMatches(
                guardianJson = guardian,
                processId = 4242L,
                processStart = processStart,
                deploymentId = "beta-v746",
            ),
            "a matching STOPPED tombstone must be recognized",
        )
        assertFalse(
            LifecycleTrace.hardCapStoppedGuardianStateMatches(
                guardian.replace("\"intent\":\"STOPPED\"", "\"intent\":\"RUNNING\""),
                4242L,
                processStart,
                "beta-v746",
            ),
            "RUNNING state must never be treated as a hard-cap stop tombstone",
        )
        assertFalse(
            LifecycleTrace.hardCapStoppedGuardianStateMatches(
                guardian,
                4243L,
                processStart,
                "beta-v746",
            ),
            "a stale PID must not suppress a new lifecycle heartbeat",
        )
        assertFalse(
            LifecycleTrace.hardCapStoppedGuardianStateMatches(
                guardian,
                4242L,
                processStart.plusSeconds(1),
                "beta-v746",
            ),
            "a stale process start time must not suppress a new lifecycle heartbeat",
        )
        assertFalse(
            LifecycleTrace.hardCapStoppedGuardianStateMatches(
                guardian,
                4242L,
                processStart,
                "beta-v747",
            ),
            "a stale deployment id must not suppress a new lifecycle heartbeat",
        )
        assertFalse(
            LifecycleTrace.hardCapStoppedGuardianStateMatches(
                guardian.replace("\"hardCapRunId\":\"run-1\",", ""),
                4242L,
                processStart,
                "beta-v746",
            ),
            "a STOPPED state without a hard-cap run id is not authoritative",
        )
    }
}
