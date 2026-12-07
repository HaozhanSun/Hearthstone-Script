package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.core.IdleWatchdogRestartSequence
import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.listener.log.PowerLogListener
import club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
import club.xiaojiawei.hsscript.status.surrender.MulliganRankDispatchBarrier
import club.xiaojiawei.hsscriptbase.enums.WarPhaseEnum
import java.nio.file.Files
import java.nio.file.Path
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BetaCandidateScreenRecoveryIntegrationTest {

    @Test
    fun `saved progress restart modal is classified above result and uses guarded candidate restart`() {
        val image = ImageIO.read(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/saved-progress-restart-modal-sanitized.png",
            ) ?: error("missing sanitized incident screenshot"),
        )
        val model = javaClass.getResource("/resources/tessdata/chi_sim.traineddata")
            ?: error("missing classpath Chinese Tesseract model")
        val tessData = File(model.toURI()).parentFile
        val text = ScreenStateRecovery.readSavedProgressRestartModalRoiForTest(image, tessData)
        assertTrue(text.contains("进度已保存") || text.contains("进度已保生"), "modal body OCR was: $text")
        assertTrue(text.contains("重新启动") || text.contains("重新局动"), "restart OCR was: $text")
        assertTrue(text.contains("继续游戏") || text.contains("继续游允"), "continue OCR was: $text")
        assertTrue(ScreenStateRecovery.hasCenteredModalPanel(image))
        assertEquals(
            "SAVED_PROGRESS_RESTART_REQUIRED",
            ScreenStateRecovery.classifyCapturedImageForTest(image, tessData),
            "full production screen classifier must recognize the supplied capture",
        )
        val classification = UpstreamScreenStateRecovery.classifyFreshScreenForWatchdog(text, image)
        assertEquals("SAVED_PROGRESS_RESTART_REQUIRED", classification.screen)
        assertEquals(
            "SAVED_PROGRESS_RESTART_REQUIRED",
            ScreenStateRecovery.recoveryTransitionForTest(
                text,
                targeted = mapOf(ScreenStateRoiSelector.SAVED_PROGRESS_RESTART_MODAL_ROI to text),
                centeredModalPanelVisual = true,
            )?.screen,
        )

        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = classification.screen!!,
            mode = classification.mode,
            confidence = classification.confidence,
            evidence = classification.evidence,
            pid = 41_020L,
            hwnd = "hwnd-41020",
            screenshot = "synthetic-saved-progress-modal.png",
            perceptualFingerprint = 0x41020L,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = true,
            foregroundConfirmed = true,
        )
        val candidate = BetaScreenRecoveryService.candidateSnapshotForTest(0L, observation)
            .copy(working = true, paused = false)
        val watchdog = BetaCandidateScreenWatchdog()
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(candidate).action)
        val due = watchdog.observe(candidate.copy(
            nowMs = BetaCandidateScreenWatchdog.DEFAULT_STABLE_THRESHOLD_MS,
        ))
        assertEquals(BetaCandidateScreenWatchdog.Action.RESTART, due.action)

        val actions = mutableListOf<String>()
        assertTrue(BetaScreenRecoveryService.dispatchCandidateRestartForTest(
            decision = due,
            observation = observation,
            currentPid = observation.pid,
            currentHwnd = observation.hwnd,
            currentWindowVerified = true,
            restartAction = { actions += "restart" },
        ))
        assertFalse(BetaScreenRecoveryService.dispatchCandidateRestartForTest(
            decision = due,
            observation = observation,
            currentPid = observation.pid,
            currentHwnd = observation.hwnd,
            currentWindowVerified = true,
            pausedOverride = true,
            restartAction = { actions += "paused" },
        ), "manual pause remains a hard veto")
        assertFalse(BetaScreenRecoveryService.dispatchCandidateRestartForTest(
            decision = due,
            observation = observation.copy(noActiveMatchmakingEvidence = false),
            currentPid = observation.pid,
            currentHwnd = observation.hwnd,
            currentWindowVerified = true,
            restartAction = { actions += "queued" },
        ), "active queue evidence remains a hard veto")
        assertEquals(listOf("restart"), actions)

        val ordinaryResult = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/beta-live-platinum9-rank-reward-20261121.png"),
        ).use(ImageIO::read)
        assertEquals("RANK_PROGRESS_CONTINUATION", UpstreamScreenStateRecovery.classifyFreshScreenForWatchdog(
            "点击继续",
            ordinaryResult,
        ).screen)
    }

    @Test
    fun `saved progress COMPLETE proof is not discarded by current session readiness and age survives capture loss`() {
        val original = ScreenStateRecovery.FreshScreenObservation(
            screen = "SAVED_PROGRESS_RESTART_REQUIRED",
            mode = "CASUAL",
            confidence = 100,
            evidence = "saved-progress-modal-ocr",
            pid = 41_020L,
            hwnd = "hwnd-41020",
            screenshot = "fresh-saved-progress-modal.png",
            perceptualFingerprint = 0x41020L,
            currentSessionReady = true,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = true,
            foregroundConfirmed = true,
        )
        val first = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = 0L,
            observation = original,
            rememberAuthorizedObservation = true,
            authoritativeTerminalProof = true,
            workingOverride = true,
            pausedOverride = false,
            inWarOverride = false,
        ).copy(working = true, paused = false)
        assertTrue(first.savedProgressRecoveryAuthorized)
        val staleSessionOnly = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = 0L,
            observation = original,
            authoritativeTerminalProof = false,
            workingOverride = true,
            pausedOverride = false,
            inWarOverride = false,
        ).copy(working = true, paused = false)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_TERMINAL,
            BetaCandidateScreenWatchdog().observe(staleSessionOnly).action,
            "currentSessionReady alone is not terminal COMPLETE proof",
        )

        val watchdog = BetaCandidateScreenWatchdog()
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(first).action)
        val missing = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = 150_000L,
            observation = null,
            authoritativeTerminalProof = true,
        ).copy(working = true, paused = false)
        val uncertain = watchdog.observe(missing)
        assertEquals(BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN, uncertain.action)
        assertEquals(150_000L, uncertain.stableForMs, "capture loss preserves elapsed age but cannot dispatch")

        val replacementProcessCapture = original.copy(
            pid = 41_021L,
            hwnd = "hwnd-41021",
            screenshot = "fresh-saved-progress-modal-after-process-loss.png",
            perceptualFingerprint = 0x41021L,
        )
        val fresh = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = 160_000L,
            observation = replacementProcessCapture,
            authoritativeTerminalProof = true,
            workingOverride = true,
            pausedOverride = false,
            inWarOverride = false,
        ).copy(working = true, paused = false)
        val due = watchdog.observe(fresh)
        assertEquals(BetaCandidateScreenWatchdog.Action.RESTART, due.action)
        assertEquals(160_000L, due.stableForMs)

        val actions = mutableListOf<String>()
        assertTrue(BetaScreenRecoveryService.dispatchCandidateRestartForTest(
            decision = due,
            observation = replacementProcessCapture,
            currentPid = replacementProcessCapture.pid,
            currentHwnd = replacementProcessCapture.hwnd,
            currentWindowVerified = true,
            authoritativeTerminalProofOverride = true,
            restartAction = { actions += "restart" },
        ))
        assertFalse(BetaScreenRecoveryService.dispatchCandidateRestartForTest(
            decision = due,
            observation = replacementProcessCapture.copy(screenshot = null),
            currentPid = replacementProcessCapture.pid,
            currentHwnd = replacementProcessCapture.hwnd,
            currentWindowVerified = true,
            authoritativeTerminalProofOverride = true,
            restartAction = { actions += "stale-capture" },
        ), "the elapsed timer does not authorize dispatch from a stale capture")
        assertEquals(listOf("restart"), actions)
    }

    @BeforeEach
    fun resetSharedTerminalStateBeforeTest() {
        resetSharedTerminalState()
    }

    @AfterEach
    fun resetCandidateObservation() {
        resetSharedTerminalState()
    }

    private fun resetSharedTerminalState() {
        BetaScreenRecoveryService.resetCandidateObservationForTest()
        LifecycleTrace.resetMatchmakingEvidenceForTest()
        PowerLogListener.resetTerminalInputFenceForTest()
        MandatoryRankSurrenderGuard.resetForTest()
        MulliganRankDispatchBarrier.resetForTest()
        WarEx.inWar = false
        WarEx.war.currentPhase = WarPhaseEnum.FILL_DECK
    }

    @Test
    fun `empty-session Battle net handoff enters the bounded candidate chain without OCR`() {
        val fixture = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/battlenet-launcher-startup-live-20261031-redacted.png"),
        ).use(ImageIO::read)
        assertTrue(BattleNetLauncherVisualPolicy.isVisible(fixture))

        val classification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(fixture, currentSessionReady = false),
        )
        assertEquals("STARTUP_LAUNCHER", classification.screen)
        assertEquals(96, classification.confidence)
        assertEquals("battlenet-launcher-empty-session-visual", classification.evidence)
        assertNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(fixture, currentSessionReady = true),
            "the launcher visual is a pre-session handoff proof only",
        )

        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = requireNotNull(classification.screen),
            mode = classification.mode,
            confidence = classification.confidence,
            evidence = classification.evidence,
            pid = 33888L,
            hwnd = "native@0x13a07f4",
            screenshot = "battlenet-launcher-startup-live-20261031-redacted.png",
            perceptualFingerprint = 0x015028L,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = false,
            foregroundConfirmed = true,
        )
        val watchdog = BetaCandidateScreenWatchdog()
        val first = BetaScreenRecoveryService.candidateSnapshotForTest(0L, observation)
            .copy(working = true, paused = false)
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(first).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT,
            watchdog.observe(first.copy(nowMs = 119_999L)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(first.copy(nowMs = 120_000L)).action,
            "the exact launcher handoff can reach the existing serialized restart chain only after two minutes",
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_MATCHMAKING,
            BetaCandidateScreenWatchdog().observe(first.copy(noActiveMatchmakingEvidence = false)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_MANUAL_PAUSE,
            BetaCandidateScreenWatchdog().observe(first.copy(paused = true)).action,
        )

        val recoverySource = Files.readString(sourceRootFrom(Path.of("")).resolve(
            "src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt",
        ))
        assertTrue(
            recoverySource.contains("battlenet-launcher-empty-session-visual") &&
                recoverySource.contains("visual.battleNetLauncherVisual") &&
                recoverySource.contains("foregroundConfirmed = captureResult.foregroundConfirmed"),
            "the production candidate callsite must classify the launcher structurally before OCR",
        )
        val serviceSource = Files.readString(sourceRootFrom(Path.of("")).resolve(
            "src/main/java/club/xiaojiawei/hsscript/status/BetaScreenRecoveryService.kt",
        ))
        assertTrue(
            serviceSource.contains("observation.currentSessionReady &&") &&
                serviceSource.contains("hasAuthorizedTerminalVisualProof(observation)"),
            "the final restart fence must ignore stale terminal latches for an empty-session launcher",
        )
    }

    @Test
    fun `HUB chooser reprobe uses structural candidate classification and bounded OCR fallback`() {
        val source = Files.readString(sourceRootFrom(Path.of("")).resolve(
            "src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt",
        ))
        val methodStart = source.indexOf("fun scheduleReadOnlyHubModeChooserReprobe()")
        val methodEnd = source.indexOf("private const val STARTUP_MODE_ENTRY_REPROBE_DELAY_MS", methodStart)
        assertTrue(methodStart >= 0 && methodEnd > methodStart, "the startup chooser reprobe callsite must remain present")
        val reprobeMethod = source.substring(methodStart, methodEnd)
        assertTrue(
            reprobeMethod.contains("observeFreshScreenForBetaCandidateWatchdog()"),
            "the Beta chooser reprobe must use the structural candidate observation path",
        )
        assertFalse(
            reprobeMethod.contains("observeFreshScreenForWatchdog()"),
            "the chooser reprobe must not re-enter the unbounded generic OCR path",
        )

        val chooser = requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/hub-mode-chooser-live-20261029-035630.png",
        )).use(ImageIO::read)
        assertTrue(HubModeChooserVisualPolicy.isVisible(chooser))
        val structural = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(chooser, currentSessionReady = false),
        )
        assertEquals("TOURNAMENT", structural.screen)
        assertEquals("HUB", structural.mode)
        assertEquals("hub-mode-chooser-visual", structural.evidence)

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        assertEquals("TIMEOUT", ScreenStateRecovery.runCandidateOcrBoundedForTest(50L) {
            started.countDown()
            while (!release.await(10L, TimeUnit.MILLISECONDS)) {
                // Simulate the native Tesseract call that ignores interruption.
            }
        })
        assertTrue(started.await(1L, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test
    fun `current session active game or fresh queue evidence skips candidate OCR`() {
        assertTrue(ScreenStateRecovery.betaCandidateOcrShouldSkipForTest(
            currentSessionReady = true,
            inWar = false,
        ))
        assertTrue(ScreenStateRecovery.betaCandidateOcrShouldSkipForTest(
            currentSessionReady = false,
            inWar = true,
        ))
        assertFalse(ScreenStateRecovery.betaCandidateOcrShouldSkipForTest(
            currentSessionReady = false,
            inWar = false,
        ))
        assertTrue(ScreenStateRecovery.betaCandidateOcrShouldSkipForTest(
            currentSessionReady = false,
            inWar = false,
            queueVisible = true,
        ), "a fresh SEARCHING visual must bypass candidate OCR")
        assertTrue(ScreenStateRecovery.betaCandidateOcrShouldSkipForTest(
            currentSessionReady = false,
            inWar = false,
            recentActiveScreen = true,
        ), "a recently authorized SEARCHING screen must bypass candidate OCR")
        assertTrue(ScreenStateRecovery.betaCandidateOcrShouldSkipForTest(
            currentSessionReady = false,
            inWar = false,
            shortEntryGuard = true,
        ), "the bounded queue-entry race guard must bypass candidate OCR")

        val source = Files.readString(sourceRootFrom(Path.of("")).resolve(
            "src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt",
        ))
        val skip = source.indexOf("val skipCandidateOcr = shouldSkipBetaCandidateOcrForCapture(")
        val boundedOcr = source.indexOf("runCandidateOcrBounded(capture)")
        assertTrue(skip >= 0 && boundedOcr > skip,
            "current-session/active-game/queue short-circuit must precede candidate OCR")
        assertTrue(source.contains("screen = if (queueFence) \"MATCHMAKING\" else \"GAMEPLAY\""),
            "the short-circuit must retain active queue classification when fresh evidence is present")
        assertTrue(source.contains("recentActiveScreen = LifecycleTrace.hasRecentActiveMatchmakingScreen()") &&
            source.contains("shortEntryGuard = LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()"),
            "the short-circuit must use only fresh queue evidence or the bounded entry guard")

        val activeGame = ScreenStateRecovery.FreshScreenObservation(
            screen = "GAMEPLAY",
            mode = "TOURNAMENT",
            confidence = 98,
            evidence = "current-session-or-active-game-no-ocr",
            pid = 20_632L,
            hwnd = "native@0x923029e",
            screenshot = null,
            perceptualFingerprint = 1L,
            currentSessionReady = true,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = false,
            foregroundConfirmed = true,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_GAME,
            BetaCandidateScreenWatchdog().observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(0L, activeGame)
                    .copy(working = true, paused = false, inWar = true),
            ).action,
            "current active game must defer before any OCR-derived recovery action",
        )
        val queue = activeGame.copy(
            screen = "MATCHMAKING",
            evidence = "matchmaking-search-visual",
            noActiveMatchmakingEvidence = false,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_GAME,
            BetaCandidateScreenWatchdog().observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(0L, queue)
                    .copy(working = true, paused = false, inWar = true),
            ).action,
            "a current game fence remains stronger than queue-screen recovery",
        )
    }

    @Test
    fun `fresh active matchmaking observation cannot dispatch a restart`() {
        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = "MATCHMAKING",
            mode = "CASUAL",
            confidence = 96,
            evidence = "matchmaking-search-screen-visible",
            pid = 38_552L,
            hwnd = "native@0xqueue",
            screenshot = null,
            perceptualFingerprint = 0x1234L,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = false,
            hubModeChooserVisible = false,
            modalVisible = false,
            foregroundConfirmed = true,
        )
        val snapshot = BetaScreenRecoveryService.candidateSnapshotForTest(0L, observation)
            .copy(working = true, paused = false, inWar = false, terminal = false)
        val watchdog = BetaCandidateScreenWatchdog()

        repeat(4) { tick ->
            assertEquals(
                BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_MATCHMAKING,
                watchdog.observe(snapshot.copy(nowMs = tick * 120_000L)).action,
            )
        }
    }

    @Test
    fun `verified queue close clears exact latches and real startup handoff gate is one use`() {
        val previousPause = PauseStatus.isPause
        val previousWorking = WorkTimeListener.working
        PauseStatus.setAutomaticPause(false)
        WorkTimeListener.working = true
        StartupQuestOverlayRecoveryFence.begin()
        LifecycleTrace.markActiveMatchmakingScreenObserved()
        var acceptedCallbacks = 0
        try {
            val result = BetaScreenRecoveryService.completeStuckMatchmakingRestartForTest(
                expectedGamePid = 38_552L,
                restartGeneration = 17L,
                onHandoffAccepted = { acceptedCallbacks++ },
            )
            assertTrue(result.first, "the verified close must arm the real Beta handoff capability")
            assertTrue(result.second, "the first actual startup.handoff gate must be accepted")
            assertFalse(result.third, "the same one-use capability must reject a duplicate handoff")
            assertEquals(1, acceptedCallbacks)
            assertFalse(LifecycleTrace.hasRecentActiveMatchmakingScreen())
            assertFalse(LifecycleTrace.hasRecentMatchmakingInputIntent())

            LifecycleTrace.markActiveMatchmakingScreenObserved()
            StartupQuestOverlayRecoveryFence.begin()
            val freshQueueVeto = ActionDispatchGate.withIdleWatchdogRestartHandoffTestRuntime(
                betaChannel = true,
                gameAlive = false,
                paused = false,
                working = true,
                activeMatchmaking = true,
                currentSessionReady = false,
                guardianAuthorized = true,
                expectedPidStillAbsent = true,
                restartGenerationMatches = true,
            ) {
                ActionDispatchGate.armBetaIdleWatchdogRestartHandoff(
                    expectedGamePid = 38_552L,
                    restartGeneration = 18L,
                    restartGenerationMatches = { true },
                    expectedPidStillAbsent = { true },
                    handoffStillAuthorized = { true },
                )
            }
            assertFalse(freshQueueVeto, "fresh queue evidence must veto a new handoff arm")

            val changedGenerationVeto = BetaScreenRecoveryService.completeStuckMatchmakingRestartForTest(
                expectedGamePid = 38_552L,
                restartGeneration = 19L,
                restartGenerationMatches = false,
            ).first
            assertFalse(changedGenerationVeto, "a stale restart generation must not arm a new handoff")
        } finally {
            ActionDispatchGate.resetRecoveryHandoffCapabilitiesForTest()
            PauseStatus.setAutomaticPause(previousPause)
            WorkTimeListener.working = previousWorking
        }
    }

    @Test
    fun `startup HUB chooser short-circuits OCR while modal unknown and queue remain fenced`() {
        val hub = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/hub-mode-chooser-live-20261029-035630.png"),
        ).use(ImageIO::read)
        val classification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(hub, currentSessionReady = false),
        )
        assertEquals("TOURNAMENT", classification.screen)
        assertEquals("HUB", classification.mode)
        assertEquals("hub-mode-chooser-visual", classification.evidence)
        assertNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(hub, currentSessionReady = true),
            "current-session frames are handled by the active-game short-circuit, not startup HUB proof",
        )

        val unknown = BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB)
        assertNull(ScreenStateRecovery.classifyBetaCandidateVisualForTest(unknown))
        assertTrue(
            ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
                unknown,
                currentSessionReady = true,
            ),
            "an unknown current-session frame must remain fail-closed behind the active-session fence",
        )
        val modal = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/start-game-error-dialog-over-deck-selection.png"),
        ).use(ImageIO::read)
        assertNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(modal),
            "a centered modal must continue through the bounded OCR/dialog path",
        )
        val reconnectModal = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/reconnect-failure-dialog-over-deck-selection.png"),
        ).use(ImageIO::read)
        assertNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(reconnectModal),
            "a reconnect dialog must continue through the bounded OCR/reconnect path",
        )

        val source = Files.readString(sourceRootFrom(Path.of("")).resolve(
            "src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt",
        ))
        val visual = source.indexOf("val visualClassification = if (useUpstreamClassifier)")
        val ocr = source.indexOf("runCandidateOcrBounded(capture)", visual.coerceAtLeast(0))
        assertTrue(visual >= 0 && ocr > visual,
            "the exact visual classifier callsite must precede candidate OCR")
        assertTrue(source.contains("evidence = \"hub-mode-chooser-visual\""),
            "the shared visual classifier must retain the exact HUB evidence label")

        val queueObservation = ScreenStateRecovery.FreshScreenObservation(
            screen = "TOURNAMENT",
            mode = "HUB",
            confidence = 94,
            evidence = "hub-mode-chooser-visual",
            pid = 33_572L,
            hwnd = "native@0x923029e",
            screenshot = null,
            perceptualFingerprint = 2L,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = false,
            hubModeChooserVisible = true,
            modalVisible = false,
            foregroundConfirmed = true,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_MATCHMAKING,
            BetaCandidateScreenWatchdog().observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(0L, queueObservation)
                    .copy(working = true, paused = false),
            ).action,
            "a current queue fence must override a visually healthy HUB chooser",
        )

        val loading = startupLoadingVisualFixture()
        val loadingClassification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(
                loading,
                currentSessionReady = false,
            ),
        )
        assertEquals("LOADING", loadingClassification.screen)
        assertEquals("STARTUP", loadingClassification.mode)
        assertEquals("startup-loading-visual", loadingClassification.evidence)
        assertNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(loading, currentSessionReady = true),
            "a loading palette is not a pre-session proof once a current game session is authoritative",
        )
        assertTrue(
            sourceContainsStartupLoadingVisualBranch(),
            "the exact startup loading visual must be classified before candidate OCR",
        )
        val darkerProductionPalette = startupLoadingVisualFixture(
            background = Color(40, 35, 32),
            warmHeader = true,
        )
        assertEquals(
            "startup-loading-visual",
            requireNotNull(
                ScreenStateRecovery.classifyBetaCandidateVisualForTest(
                    darkerProductionPalette,
                    currentSessionReady = false,
                ),
            ).evidence,
            "the darker 07:09 production palette must remain OCR-free classified",
        )
        val liveLoading = requireNotNull(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/startup-loading-live-20261122-070919.png",
            ),
        ).use(ImageIO::read)
        val liveLoadingClassification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(
                liveLoading,
                currentSessionReady = false,
            ),
        ) { ScreenStateRecovery.startupLoadingVisualDiagnosticsForTest(liveLoading) }
        assertEquals("LOADING", liveLoadingClassification.screen)
        assertEquals("startup-loading-visual", liveLoadingClassification.evidence)
        assertNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(liveLoading, currentSessionReady = true),
            "the captured startup loading frame cannot authorize a current-session recovery",
        )

        val eventQuest = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/event-quest-completion-popup-20261030.png"),
        ).use(ImageIO::read)
        assertNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(eventQuest),
            "an event-quest popup must not be mistaken for startup loading",
        )
    }

    @Test
    fun `centered modal fingerprint ignores animated underlay but changes with modal content`() {
        val first = modalFixture(background = Color(18, 42, 78), modalVariant = 0)
        val animatedUnderlay = modalFixture(background = Color(118, 28, 36), modalVariant = 0)
        val changedModal = modalFixture(background = Color(18, 42, 78), modalVariant = 1)

        assertEquals(
            ScreenStateRecovery.centeredModalPanelFingerprintForTest(first),
            ScreenStateRecovery.centeredModalPanelFingerprintForTest(animatedUnderlay),
            "candidate identity must ignore animation outside the centered modal ROI",
        )
        assertNotEquals(
            ScreenStateRecovery.centeredModalPanelFingerprintForTest(first),
            ScreenStateRecovery.centeredModalPanelFingerprintForTest(changedModal),
            "a changed dialog must start a new candidate episode",
        )
    }

    @Test
    fun `known start game error fixture classifies and reaches restart at exactly two minutes`() {
        val fixture = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/start-game-error-dialog-over-deck-selection.png"),
        ).use(ImageIO::read)
        val classification = UpstreamScreenStateRecovery.classifyFreshScreenForWatchdog(
            "发生错误 由于你的对手无法连接，游戏无法继续。请再试一次。确定",
            fixture,
        )
        assertEquals("START_GAME_ERROR_DIALOG", classification.screen)
        assertTrue(classification.confidence >= BetaCandidateScreenWatchdog.MIN_POSITIVE_CONFIDENCE)

        val watchdog = BetaCandidateScreenWatchdog()
        val first = candidate(
            nowMs = 0L,
            screen = requireNotNull(classification.screen),
            dialogScreen = classification.screen,
            confidence = classification.confidence,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = true,
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(first).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(first.copy(nowMs = BetaCandidateScreenWatchdog.DEFAULT_STABLE_THRESHOLD_MS)).action,
        )

        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = "START_GAME_ERROR_DIALOG",
            mode = null,
            confidence = classification.confidence,
            evidence = "opponent-cannot-connect-dialog",
            pid = 31_111L,
            hwnd = "native@0x31001",
            screenshot = "start-game-error-dialog-over-deck-selection.png",
            perceptualFingerprint = 0x31111L,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = true,
            foregroundConfirmed = true,
        )
        val productionWatchdog = BetaCandidateScreenWatchdog()
        val productionFirst = BetaScreenRecoveryService.candidateSnapshotForTest(0L, observation)
            .copy(working = true, paused = false)
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, productionWatchdog.observe(productionFirst).action)
        val due = productionWatchdog.observe(
            productionFirst.copy(nowMs = BetaCandidateScreenWatchdog.DEFAULT_STABLE_THRESHOLD_MS),
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESTART, due.action)

        val restarts = mutableListOf<String>()
        assertTrue(
            BetaScreenRecoveryService.dispatchCandidateRestartForTest(
                decision = due,
                observation = observation,
                currentPid = observation.pid,
                currentHwnd = observation.hwnd,
                currentWindowVerified = true,
                restartAction = { restarts += "restart" },
            ),
            "a fresh exact disconnect dialog with no current game session may recover the live client",
        )
        assertEquals(listOf("restart"), restarts)
        assertFalse(
            BetaScreenRecoveryService.dispatchCandidateRestartForTest(
                decision = due,
                observation = observation,
                currentPid = observation.pid,
                currentHwnd = observation.hwnd,
                currentWindowVerified = true,
                pausedOverride = true,
                restartAction = { restarts += "paused-restart" },
            ),
            "manual pause remains a final dispatch veto",
        )
        assertFalse(
            BetaScreenRecoveryService.dispatchCandidateRestartForTest(
                decision = due,
                observation = observation.copy(noActiveMatchmakingEvidence = false),
                currentPid = observation.pid,
                currentHwnd = observation.hwnd,
                currentWindowVerified = true,
                restartAction = { restarts += "queue-restart" },
            ),
            "queue evidence remains a final dispatch veto",
        )
        assertEquals(listOf("restart"), restarts)

        val completedSession = observation.copy(currentSessionReady = true)
        val unprovenSession = BetaScreenRecoveryService.candidateSnapshotForTest(
            5L,
            completedSession,
        ).copy(working = true, paused = false, terminal = true, authoritativeTerminalProof = false)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_TERMINAL,
            BetaCandidateScreenWatchdog().observe(unprovenSession).action,
            "a current session plus stale terminal latch cannot authorize this modal",
        )
        val terminalFirst = BetaScreenRecoveryService.candidateSnapshotForTest(10L, completedSession)
            .copy(working = true, paused = false, terminal = true, authoritativeTerminalProof = true)
        val terminalWatchdog = BetaCandidateScreenWatchdog()
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, terminalWatchdog.observe(terminalFirst).action)
        val terminalDue = terminalWatchdog.observe(
            terminalFirst.copy(nowMs = 10L + BetaCandidateScreenWatchdog.DEFAULT_STABLE_THRESHOLD_MS),
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESTART, terminalDue.action)
        assertTrue(
            BetaScreenRecoveryService.dispatchCandidateRestartForTest(
                decision = terminalDue,
                observation = completedSession,
                currentPid = completedSession.pid,
                currentHwnd = completedSession.hwnd,
                currentWindowVerified = true,
                authoritativeTerminalProofOverride = true,
                restartAction = { restarts += "terminal-restart" },
            ),
            "a current session is eligible only with authoritative completed Power.log proof",
        )
        assertEquals(listOf("restart", "terminal-restart"), restarts)
    }

    @Test
    fun `live Platinum 9 reward classification survives stale fill-deck session and reaches bounded restart`() {
        val fixture = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/beta-live-platinum9-rank-reward-20261121.png"),
        ).use(ImageIO::read)
        assertEquals("RANK_PROGRESS_CONTINUATION", UpstreamScreenStateRecovery.classifyImageForResultFixture(fixture))
        assertFalse(
            ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
                fixture,
                currentSessionReady = true,
            ),
            "the exact result visual must bypass the generic current-session OCR skip",
        )
        assertTrue(
            ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
                fixture,
                currentSessionReady = true,
                inWar = true,
            ),
            "an active game remains an OCR-skip/fence even when the frame resembles a result",
        )
        assertTrue(
            ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
                fixture,
                currentSessionReady = true,
                queueVisible = true,
            ),
            "fresh queue evidence must retain the matchmaking fence",
        )
        assertTrue(
            ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
                fixture,
                currentSessionReady = true,
                recentActiveScreen = true,
            ) && ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
                fixture,
                currentSessionReady = true,
                shortEntryGuard = true,
            ),
            "recent queue and short-entry evidence must retain their fences",
        )

        val currentIncidentFixture = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/beta-live-platinum9-rank-reward-20261122-082555.png"),
        ).use(ImageIO::read)
        assertEquals(
            "RANK_PROGRESS_CONTINUATION",
            UpstreamScreenStateRecovery.classifyImageForResultFixture(currentIncidentFixture),
            "the current Platinum 9 frame must enter the production result path before the watchdog fallback",
        )

        // This is the production handoff shape from the incident: stale
        // lifecycle phase FILL_DECK/current-session remains true while the
        // current Power.log has no new bytes. Drive the actual classifier
        // result through BetaScreenRecoveryService.candidateSnapshotForTest;
        // only authoritative terminal proof is supplied by the test seam.
        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = "RANK_PROGRESS_CONTINUATION",
            mode = "GAMEPLAY",
            confidence = 93,
            evidence = "post-result-rank-progress-visual",
            pid = 29_000L,
            hwnd = "0x27010",
            screenshot = "beta-live-platinum9-rank-reward-20261121.png",
            perceptualFingerprint = 0x39690b06L,
            currentSessionReady = true,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = true,
            foregroundConfirmed = true,
        )
        val reward = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = 0L,
            observation = observation,
        ).copy(working = true, paused = false)
        assertEquals("RANK_PROGRESS_CONTINUATION", reward.screen)
        assertTrue(reward.currentSessionReady)
        assertTrue(reward.terminal)
        assertTrue(reward.noActiveMatchmakingEvidence)
        assertFalse(
            BetaScreenRecoveryService.candidateSnapshotForTest(
                now = 0L,
                observation = observation.copy(currentSessionReady = false),
            ).terminal,
            "rank visual alone cannot mint terminal proof without current-session evidence",
        )
        assertFalse(
            BetaScreenRecoveryService.candidateSnapshotForTest(
                now = 0L,
                observation = observation.copy(noActiveMatchmakingEvidence = false),
            ).terminal,
            "rank visual cannot mint terminal proof while queue evidence is active",
        )
        val watchdog = BetaCandidateScreenWatchdog()
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(reward).action)
        assertEquals(BetaCandidateScreenWatchdog.Action.WAIT,
            watchdog.observe(reward.copy(nowMs = 119_999L)).action)
        assertEquals(BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(reward.copy(nowMs = 120_000L)).action)

        assertEquals(BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_GAME,
            BetaCandidateScreenWatchdog().observe(reward.copy(inWar = true)).action)
        assertEquals(BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_MATCHMAKING,
            BetaCandidateScreenWatchdog().observe(reward.copy(noActiveMatchmakingEvidence = false)).action)
        assertEquals(BetaCandidateScreenWatchdog.Action.DEFER_MANUAL_PAUSE,
            BetaCandidateScreenWatchdog().observe(reward.copy(paused = true)).action)

        assertEquals(
            PostResultRankProgressPolicy.Action.CONTINUE,
            PostResultRankProgressPolicy.decide(
                rankProgressVisible = true,
                terminalCleanupAuthorized = true,
                captureAuthorized = true,
                rankProgressInputAttempts = 0,
            ),
            "ordinary rank-result recovery still owns the first Continue action before the two-minute fallback",
        )
        val recoverySource = Files.readString(sourceRootFrom(Path.of("")).resolve(
            "src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt",
        ))
        val rankBranch = recoverySource.indexOf("ScreenKind.RANK_PROGRESS_CONTINUATION ->")
        assertTrue(rankBranch >= 0)
        assertTrue(
            recoverySource.indexOf("GameUtil.dismissStaleGameEndScreen(", rankBranch) > rankBranch,
            "the normal rank branch must dispatch bounded Continue cleanup before watchdog restart is considered",
        )
    }

    @Test
    fun `live Platinum 10 rank-up frame reaches production candidate and boundary fallback`() {
        val fixture = requireNotNull(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/beta-live-platinum10-rank-reward-20261122-152811.png",
            ),
        ).use(ImageIO::read)
        val classification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(
                fixture,
                currentSessionReady = true,
                configuredDeckStrategy = false,
                configuredRunMode = false,
                purpose = ScreenRecoveryCapturePurpose.SCREEN_STATE_RECOVERY,
            ),
        ) {
            "the exact current-session Platinum 10 frame must reach the production candidate classifier"
        }
        assertEquals("RANK_PROGRESS_CONTINUATION", classification.screen)
        assertEquals("rank-progress-continue-visual", classification.evidence)

        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = requireNotNull(classification.screen),
            mode = classification.mode,
            confidence = classification.confidence,
            evidence = classification.evidence,
            pid = 30220L,
            hwnd = "native@0x7306d6",
            screenshot = "beta-live-platinum10-rank-reward-20261122-152811.png",
            perceptualFingerprint = 0xc3a67211L,
            currentSessionReady = true,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = true,
            foregroundConfirmed = true,
        )
        val candidate = BetaScreenRecoveryService.candidateSnapshotForTest(0L, observation)
            .copy(working = true, paused = false)
        assertTrue(candidate.terminal)
        val watchdog = BetaCandidateScreenWatchdog()
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(candidate).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT,
            watchdog.observe(candidate.copy(nowMs = 119_999L)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(candidate.copy(nowMs = 120_000L)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_MATCHMAKING,
            BetaCandidateScreenWatchdog().observe(candidate.copy(noActiveMatchmakingEvidence = false)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_MANUAL_PAUSE,
            BetaCandidateScreenWatchdog().observe(candidate.copy(paused = true)).action,
        )
    }

    @Test
    fun `authoritative Power log plus live Platinum 9 frame reaches one guarded restart at the boundary`() {
        val fixture = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/beta-live-platinum9-rank-reward-20261122-082555.png"),
        ).use(ImageIO::read)
        assertEquals("RANK_PROGRESS_CONTINUATION", UpstreamScreenStateRecovery.classifyImageForResultFixture(fixture))
        val betaClassification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(
                fixture,
                currentSessionReady = true,
                configuredDeckStrategy = false,
                configuredRunMode = false,
                purpose = ScreenRecoveryCapturePurpose.STALE_CLIENT_PROBE,
            ),
            { "the exact live result frame must reach the production Beta candidate classifier before OCR" },
        )
        assertEquals("RANK_PROGRESS_CONTINUATION", betaClassification.screen)
        assertEquals("rank-progress-continue-visual", betaClassification.evidence)
        val screenStateResultClassification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(
                fixture,
                currentSessionReady = true,
                configuredDeckStrategy = false,
                configuredRunMode = false,
                purpose = ScreenRecoveryCapturePurpose.SCREEN_STATE_RECOVERY,
            ),
            { "the current-session terminal result must also classify on the real SCREEN_STATE_RECOVERY purpose" },
        )
        assertEquals("RANK_PROGRESS_CONTINUATION", screenStateResultClassification.screen)
        assertEquals("rank-progress-continue-visual", screenStateResultClassification.evidence)

        // Reconstruct the same CREATE_GAME-scoped terminal proof used by the
        // live listener.  The outcome is CONCEDED (not a win), and only the
        // terminal UI cleanup authority is exercised here.
        PowerLogListener.observeCurrentGameTerminalEvidenceLine("D 08:17:00.000 PowerTaskList.DebugPrintPower() - CREATE_GAME")
        PowerLogListener.observeCurrentGameTerminalEvidenceLine("Player EntityID=1 PlayerID=1 GameAccountId=[hi=12 lo=34]")
        PowerLogListener.observeCurrentGameTerminalEvidenceLine("PlayerID=1, PlayerName=laz#12793")
        PowerLogListener.observeCurrentGameTerminalEvidenceLine("D 08:17:21.000 TAG_CHANGE Entity=laz#12793 tag=PLAYSTATE value=CONCEDED")
        PowerLogListener.observeCurrentGameTerminalEvidenceLine("D 08:17:21.100 TAG_CHANGE Entity=GameEntity tag=STEP value=FINAL_GAMEOVER")
        PowerLogListener.observeCurrentGameTerminalEvidenceLine("D 08:17:21.200 TAG_CHANGE Entity=GameEntity tag=STATE value=COMPLETE")
        assertNotNull(PowerLogListener.bindVerifiedLocalMulliganEntity("laz#12793"))
        assertTrue(PowerLogListener.hasVerifiedCurrentGameTerminalOutcome())
        assertEquals("CONCEDED", PowerLogListener.currentGameTerminalForVerifiedLocalPlayer()?.name)
        assertFalse(MandatoryRankSurrenderGuard.isPending())
        assertFalse(MandatoryRankSurrenderGuard.isTerminalCleanupPending())
        assertFalse(
            PowerLogListener.confirmCurrentGameTerminalDestination(
                screenKind = "RANK_PROGRESS_CONTINUATION",
                confidence = 96,
                freshCaptureAuthorized = true,
                resultPageEvidenceVisible = true,
            ),
            "a rank-continuation frame is not a post-result destination proof",
        )
        assertTrue(
            PowerLogListener.confirmCurrentGameTerminalDestination(
                screenKind = "DECK_SELECTION",
                confidence = 96,
                freshCaptureAuthorized = true,
                resultPageEvidenceVisible = false,
            ),
            "fresh deck destination proof releases only the terminal input fence; it does not create a win",
        )

        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = requireNotNull(betaClassification.screen),
            mode = betaClassification.mode,
            confidence = betaClassification.confidence,
            evidence = betaClassification.evidence,
            pid = 31_000L,
            hwnd = "0x27010",
            screenshot = "beta-live-platinum9-rank-reward-20261122-082555.png",
            perceptualFingerprint = 0x082555L,
            currentSessionReady = true,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = true,
            foregroundConfirmed = true,
        )
        val first = BetaScreenRecoveryService.candidateSnapshotForTest(0L, observation)
            .copy(working = true, paused = false)
        assertTrue(first.terminal, "terminal must come from the current CREATE_GAME Power.log proof")
        val watchdog = BetaCandidateScreenWatchdog()
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(first).action)
        assertEquals(BetaCandidateScreenWatchdog.Action.WAIT, watchdog.observe(first.copy(nowMs = 119_999L)).action)
        val threshold = watchdog.observe(first.copy(nowMs = 120_000L))
        assertEquals(BetaCandidateScreenWatchdog.Action.RESTART, threshold.action)

        val restarts = mutableListOf<String>()
        assertNull(
            BetaScreenRecoveryService.candidateRestartFenceReasonForDispatchTest(
                observation,
                currentPid = observation.pid,
                currentHwnd = observation.hwnd,
                currentWindowVerified = true,
            ),
            "the guarded production seam must allow only the verified terminal frame",
        )
        assertTrue(
            BetaScreenRecoveryService.dispatchCandidateRestartForTest(
                decision = threshold,
                observation = observation,
                currentPid = observation.pid,
                currentHwnd = observation.hwnd,
                currentWindowVerified = true,
                restartAction = { restarts += "beta-close-and-canonical-starter-chain" },
            ),
        )
        assertEquals(listOf("beta-close-and-canonical-starter-chain"), restarts)

        val queue = BetaScreenRecoveryService.candidateSnapshotForTest(
            120_001L,
            observation.copy(screen = "MATCHMAKING", noActiveMatchmakingEvidence = false),
        ).copy(working = true, paused = false)
        assertEquals(BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_MATCHMAKING, BetaCandidateScreenWatchdog().observe(queue).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_GAME,
            BetaCandidateScreenWatchdog().observe(first.copy(inWar = true)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_MANUAL_PAUSE,
            BetaCandidateScreenWatchdog().observe(first.copy(paused = true)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_TERMINAL,
            BetaCandidateScreenWatchdog().observe(first.copy(terminal = false)).action,
        )
        assertTrue(
            !BetaScreenRecoveryService.dispatchCandidateRestartForTest(
                threshold.copy(action = BetaCandidateScreenWatchdog.Action.RESTART),
                observation.copy(pid = 31_001L),
                currentPid = observation.pid,
                currentHwnd = observation.hwnd,
                currentWindowVerified = true,
                restartAction = { restarts += "changed-identity" },
            ),
            "changed PID must not invoke the restart chain",
        )
        assertEquals(listOf("beta-close-and-canonical-starter-chain"), restarts)
    }

    @Test
    fun `OCR exception is contained as unknown and cannot authorize a candidate restart`() {
        assertEquals(12_000L, ScreenStateRecovery.candidateOcrTimeoutMsForTest())
        val frame = BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB)
        val classification = UpstreamScreenStateRecovery.classifyFreshScreenForWatchdogSafely(
            image = frame,
            ocrText = { error("simulated OCR provider failure") },
        )
        assertNull(classification.screen)
        assertEquals(0, classification.confidence)
        assertEquals("ocr-exception-contained", classification.evidence)

        val watchdog = BetaCandidateScreenWatchdog()
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN,
            watchdog.observe(
                BetaCandidateScreenWatchdog.Snapshot(
                    nowMs = 120_000L,
                    screen = classification.screen,
                    confidence = classification.confidence,
                    captureConfirmed = true,
                    foregroundConfirmed = true,
                    pid = 42L,
                    hwnd = "hwnd-42",
                    foregroundIdentity = "hwnd-42",
                    working = true,
                    paused = false,
                    inWar = false,
                    mulligan = false,
                    terminal = false,
                    currentSessionReady = false,
                    noActiveMatchmakingEvidence = true,
                ),
            ).action,
        )

    }

    private fun sourceContainsStartupLoadingVisualBranch(): Boolean {
        val source = Files.readString(sourceRootFrom(Path.of("")).resolve(
            "src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt",
        ))
        val visual = source.indexOf("val visualClassification = if (useUpstreamClassifier)")
        val ocr = source.indexOf("runCandidateOcrBounded(capture)", visual.coerceAtLeast(0))
        return source.contains("evidence = \"startup-loading-visual\"") &&
            source.contains("visual.warmRatio >= 0.14") &&
            visual >= 0 && ocr > visual
    }

    private fun startupLoadingVisualFixture(
        background: Color = Color(90, 35, 15),
        emblem: Color = Color(190, 104, 22),
        warmHeader: Boolean = false,
    ): BufferedImage {
        val image = BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = background
            graphics.fillRect(0, 0, image.width, image.height)
            graphics.color = emblem
            if (warmHeader) graphics.fillRect(0, 0, image.width, 50)
            graphics.fillOval(650, 100, 620, 550)
            graphics.color = Color(48, 138, 224)
            graphics.fillOval(850, 220, 220, 220)
            graphics.color = Color.WHITE
            graphics.font = graphics.font.deriveFont(42f)
            graphics.drawString("正在进入旅店", 790, 900)
        } finally {
            graphics.dispose()
        }
        return image
    }

    @Test
    fun `bounded candidate OCR timeout keeps later monitor probes responsive`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val timedOut = ScreenStateRecovery.runCandidateOcrBoundedForTest(timeoutMs = 50L, probe = {
            started.countDown()
            // Native OCR may ignore interruption; keep the surrogate in-flight
            // until the explicit release so the single-flight guard is tested.
            var interrupted = false
            while (true) {
                try {
                    if (release.await(25, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        })
        assertTrue(started.await(1, TimeUnit.SECONDS))
        assertEquals("TIMEOUT", timedOut)

        val inFlight = ScreenStateRecovery.runCandidateOcrBoundedForTest(timeoutMs = 50L, probe = { })
        assertEquals("IN_FLIGHT", inFlight)

        release.countDown()
        // The daemon probe releases the single-flight gate once native OCR
        // returns; a completed probe is accepted on the next monitor tick.
        repeat(20) {
            if (ScreenStateRecovery.runCandidateOcrBoundedForTest(timeoutMs = 50L, probe = { }) == "COMPLETED") return
            Thread.sleep(10L)
        }
        error("timed-out candidate OCR worker did not release its single-flight gate")
    }

    @Test
    fun `candidate callsite marks a null fresh capture as missing evidence rather than active queue`() {
        val missing = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = 60_000L,
            observation = null,
        )
        assertTrue(missing.observationMissing)
        assertFalse(missing.noActiveMatchmakingEvidence)
        val decision = BetaCandidateScreenWatchdog().observe(missing.copy(working = true, paused = false))
        assertEquals(BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN, decision.action)
        assertEquals("observation-missing", decision.reason)

        val currentQueueFrame = ScreenStateRecovery.FreshScreenObservation(
            screen = "DECK_SELECTION",
            mode = "TOURNAMENT",
            confidence = 94,
            evidence = "deck-selection-start-control-visual",
            pid = 31468L,
            hwnd = "0x27010",
            screenshot = null,
            perceptualFingerprint = java.lang.Long.parseUnsignedLong("86ca24794d2550c9", 16),
            currentSessionReady = false,
            noActiveMatchmakingEvidence = false,
            hubModeChooserVisible = false,
            modalVisible = false,
            foregroundConfirmed = true,
        )
        val queueDecision = BetaCandidateScreenWatchdog().observe(
            BetaScreenRecoveryService.candidateSnapshotForTest(60_000L, currentQueueFrame)
                .copy(working = true, paused = false),
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_MATCHMAKING, queueDecision.action)
        assertEquals("active-matchmaking-evidence", queueDecision.reason)

        val preSessionDeckFrame = currentQueueFrame.copy(noActiveMatchmakingEvidence = true)
        val episode = BetaCandidateScreenWatchdog()
        val initial = BetaScreenRecoveryService.candidateSnapshotForTest(
            0L,
            preSessionDeckFrame,
            rememberAuthorizedObservation = true,
        )
            .copy(working = true, paused = false)
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, episode.observe(initial).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN,
            episode.observe(BetaScreenRecoveryService.candidateSnapshotForTest(60_000L, null)
                .copy(working = true, paused = false)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN,
            episode.observe(BetaScreenRecoveryService.candidateSnapshotForTest(90_000L, null)
                .copy(working = true, paused = false)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT,
            episode.observe(BetaScreenRecoveryService.candidateSnapshotForTest(119_999L, preSessionDeckFrame)
                .copy(working = true, paused = false)).action,
            "the positive pre-session DECK_SELECTION episode survives repeated bounded missing samples",
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            episode.observe(BetaScreenRecoveryService.candidateSnapshotForTest(120_000L, preSessionDeckFrame)
                .copy(working = true, paused = false)).action,
            "the same exact PID/HWND/screen reaches the two-minute restart threshold",
        )
        val staleEpisode = BetaCandidateScreenWatchdog()
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESET_IDENTITY,
            staleEpisode.observe(BetaScreenRecoveryService.candidateSnapshotForTest(0L, preSessionDeckFrame)
                .copy(working = true, paused = false)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT,
            staleEpisode.observe(BetaScreenRecoveryService.candidateSnapshotForTest(1L, preSessionDeckFrame)
                .copy(working = true, paused = false)).action,
        )
        val retained = BetaScreenRecoveryService.candidateSnapshotForTest(20_000L, null)
            .copy(working = true, paused = false)
        assertTrue(retained.staleObservationAvailable)
        assertEquals(BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN, staleEpisode.observe(retained).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            staleEpisode.observe(BetaScreenRecoveryService.candidateSnapshotForTest(120_000L, null)
                .copy(working = true, paused = false)).action,
            "the service seam can dispatch from retained exact evidence when the final capture is unavailable",
        )
        val arbitraryUnknown = preSessionDeckFrame.copy(screen = "UNKNOWN", confidence = 0, evidence = null)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN,
            BetaCandidateScreenWatchdog().observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(0L, arbitraryUnknown)
                    .copy(working = true, paused = false),
            ).action,
            "the production candidate snapshot keeps arbitrary UNKNOWN fail-closed",
        )
        val unverified = preSessionDeckFrame.copy(foregroundConfirmed = false)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN,
            BetaCandidateScreenWatchdog().observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(0L, unverified)
                    .copy(working = true, paused = false),
            ).action,
            "a forged/default foreground flag must not authorize candidate recovery",
        )
    }

    @Test
    fun `production candidate snapshot carries accepted Start anchor through empty log and capture gaps`() {
        LifecycleTrace.resetMatchmakingEvidenceForTest()
        try {
            LifecycleTrace.markMatchmakingInputDispatched(dispatchAccepted = true, now = 1_000L)
            val anchor = requireNotNull(LifecycleTrace.matchmakingInputAnchorForCandidate(31_000L))
            val frame = ScreenStateRecovery.FreshScreenObservation(
                screen = "DECK_SELECTION",
                mode = "TOURNAMENT",
                confidence = 94,
                evidence = "deck-selection-start-control-visual",
                pid = anchor.pid ?: 31468L,
                hwnd = anchor.hwnd ?: "0x27010",
                screenshot = null,
                perceptualFingerprint = 0x1234L,
                currentSessionReady = false,
                noActiveMatchmakingEvidence = true,
                hubModeChooserVisible = false,
                modalVisible = false,
                foregroundConfirmed = true,
            )
            val first = BetaScreenRecoveryService.candidateSnapshotForTest(31_000L, frame)
                .copy(working = true, paused = false)
            assertEquals(1_000L, first.episodeAnchorMs)
            assertTrue(first.episodeAnchorPid == null || first.episodeAnchorPid == frame.pid)
            assertTrue(first.episodeAnchorHwnd == null || first.episodeAnchorHwnd == frame.hwnd)

            val watchdog = BetaCandidateScreenWatchdog()
            assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(first).action)
            assertEquals(
                BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN,
                watchdog.observe(
                    BetaScreenRecoveryService.candidateSnapshotForTest(60_000L, null)
                        .copy(working = true, paused = false),
                ).action,
            )
            assertEquals(
                BetaCandidateScreenWatchdog.Action.WAIT,
                watchdog.observe(
                    BetaScreenRecoveryService.candidateSnapshotForTest(120_999L, frame)
                        .copy(working = true, paused = false),
                ).action,
            )
            assertEquals(
                BetaCandidateScreenWatchdog.Action.RESTART,
                watchdog.observe(
                    BetaScreenRecoveryService.candidateSnapshotForTest(121_000L, frame)
                        .copy(working = true, paused = false),
                ).action,
                "the production candidate consumer must measure from accepted Start, not first capture",
            )
        } finally {
            LifecycleTrace.resetMatchmakingEvidenceForTest()
        }
    }

    @Test
    fun `fresh exact deck clears stale queue latch and retained episode reaches one restart`() {
        val liveDeckFixture = requireNotNull(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/deck-selection-screen.png",
            ),
        ).use(ImageIO::read)
        val liveDeckClassification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(
                liveDeckFixture,
                currentSessionReady = false,
                configuredDeckStrategy = true,
                configuredRunMode = true,
            ),
        )
        assertEquals("DECK_SELECTION", liveDeckClassification.screen)
        assertEquals("deck-selection-start-control-visual", liveDeckClassification.evidence)
        val frame = ScreenStateRecovery.FreshScreenObservation(
            screen = "DECK_SELECTION",
            mode = "TOURNAMENT",
            confidence = 94,
            evidence = "deck-selection-start-control-visual",
            pid = 31468L,
            hwnd = "0x27010",
            screenshot = "deck-selection-screen.png",
            perceptualFingerprint = java.lang.Long.parseUnsignedLong("86ca24794d2550c9", 16),
            currentSessionReady = false,
            noActiveMatchmakingEvidence = false,
            hubModeChooserVisible = false,
            modalVisible = false,
            foregroundConfirmed = true,
        )
        val lifecycleNow = System.currentTimeMillis()
        LifecycleTrace.markActiveMatchmakingScreenObserved(lifecycleNow - 60_000L)
        assertTrue(LifecycleTrace.hasRecentActiveMatchmakingScreen(lifecycleNow))

        val reconciled = BetaScreenRecoveryService.reconcileCandidateObservationForTest(lifecycleNow, frame)
        assertTrue(reconciled.noActiveMatchmakingEvidence)
        val episode = BetaCandidateScreenWatchdog()
        val first = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = lifecycleNow,
            observation = reconciled,
            rememberAuthorizedObservation = true,
        ).copy(working = true, paused = false)
        assertTrue(first.noActiveMatchmakingEvidence)
        assertFalse(LifecycleTrace.hasRecentActiveMatchmakingScreen(lifecycleNow))
        assertTrue(
            LifecycleTrace.hasRecentMatchmakingInputIntent(lifecycleNow),
            "reconciliation clears only the stale screen latch and retains the historical intent",
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, episode.observe(first).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT,
            episode.observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(lifecycleNow + 1L, reconciled)
                    .copy(working = true, paused = false),
            ).action,
        )

        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN,
            episode.observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(lifecycleNow + 60_000L, null)
                    .copy(working = true, paused = false),
            ).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN,
            episode.observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(lifecycleNow + 119_999L, null)
                    .copy(working = true, paused = false),
            ).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            episode.observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(lifecycleNow + 120_000L, null)
                    .copy(working = true, paused = false),
            ).action,
            "the retained exact deck identity must cross 120s despite intermittent missing captures",
        )
        assertNotEquals(
            "active-matchmaking-evidence",
            BetaScreenRecoveryService.candidateRestartFenceReasonForTest(
                reconciled,
                pidMatches = true,
                hwndMatches = true,
                currentWindowVerified = true,
                betaChannel = true,
            ),
            "the production final fence must not inherit the stale queue latch after deck reconciliation",
        )
        assertEquals(
            "active-matchmaking-evidence",
            BetaScreenRecoveryService.candidateRestartFenceReasonForTest(
                frame.copy(noActiveMatchmakingEvidence = true),
                pidMatches = true,
                hwndMatches = true,
                currentWindowVerified = true,
                activeQueueEvidence = true,
                betaChannel = true,
            ),
            "a newly observed queue race remains a hard final-dispatch veto",
        )

        LifecycleTrace.markActiveMatchmakingScreenObserved(System.currentTimeMillis())
        val liveQueueFrame = frame.copy(
            screen = "MATCHMAKING",
            evidence = "matchmaking-search-visual",
            noActiveMatchmakingEvidence = false,
        )
        assertEquals(
            "active-matchmaking-evidence",
            BetaScreenRecoveryService.candidateRestartFenceReasonForTest(
                liveQueueFrame,
                pidMatches = true,
                hwndMatches = true,
                currentWindowVerified = true,
                betaChannel = true,
            ),
            "a fresh MATCHMAKING visual remains a final-dispatch veto",
        )
        LifecycleTrace.resetMatchmakingEvidenceForTest()
        assertEquals(
            "foreground-unverified",
            BetaScreenRecoveryService.candidateRestartFenceReasonForTest(
                frame.copy(foregroundConfirmed = false, noActiveMatchmakingEvidence = true),
                pidMatches = true,
                hwndMatches = true,
                currentWindowVerified = true,
                betaChannel = true,
            ),
            "an unverified foreground capture cannot clear queue evidence",
        )

        LifecycleTrace.resetMatchmakingEvidenceForTest()
        val changedIdentity = reconciled.copy(pid = 31469L)
        val changedEpisode = BetaCandidateScreenWatchdog()
        changedEpisode.observe(first)
        val changed = changedEpisode.observe(
            BetaScreenRecoveryService.candidateSnapshotForTest(120_000L, changedIdentity)
                .copy(working = true, paused = false),
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, changed.action)
    }

    @Test
    fun `old gods promo overlay is an exact retained candidate across capture gaps`() {
        val image = requireNotNull(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/event-quest-old-gods-promo-live-20261124-210306.png",
            ),
        ).use(ImageIO::read)
        assertTrue(EventQuestPromoOverlayVisualPolicy.isVisible(image))
        assertFalse(EventQuestPromoOverlayVisualPolicy.isVisible(
            requireNotNull(javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/start-game-error-dialog-over-deck-selection.png",
            )).use(ImageIO::read),
        ), "generic error dialogs must not receive the promo close-button permit")
        val classification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(image, currentSessionReady = false),
        )
        assertEquals("EVENT_QUEST_OVERLAY", classification.screen)
        assertEquals("event-quest-promo-close-visual", classification.evidence)

        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = requireNotNull(classification.screen),
            mode = classification.mode,
            confidence = classification.confidence,
            evidence = classification.evidence,
            pid = 30_712L,
            hwnd = "native@0x210306",
            screenshot = "event-quest-old-gods-promo-live-20261124-210306.png",
            perceptualFingerprint = 0x210306L,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = true,
            foregroundConfirmed = true,
        )
        val watchdog = BetaCandidateScreenWatchdog()
        val first = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = 0L,
            observation = observation,
            rememberAuthorizedObservation = true,
        ).copy(working = true, paused = false)
        assertTrue(first.allowExtendedMissingObservationGrace)
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(first).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT,
            watchdog.observe(BetaScreenRecoveryService.candidateSnapshotForTest(1L, observation).copy(working = true, paused = false)).action,
        )
        val missing119999 = BetaScreenRecoveryService.candidateSnapshotForTest(119_999L, null)
            .copy(working = true, paused = false)
        assertEquals(BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN, watchdog.observe(missing119999).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(120_000L, null)
                    .copy(working = true, paused = false),
            ).action,
            "same verified promo identity must reach the bounded restart despite capture contention",
        )

        val queued = missing119999.copy(noActiveMatchmakingEvidence = false)
        assertEquals(BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN, BetaCandidateScreenWatchdog().apply {
            observe(first)
        }.observe(queued).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_MANUAL_PAUSE,
            BetaCandidateScreenWatchdog().observe(first.copy(paused = true)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_GAME,
            BetaCandidateScreenWatchdog().observe(first.copy(inWar = true)).action,
        )
    }

    @Test
    fun `live structural Event Quest overlay is retained across gaps and dispatches only with live identity`() {
        val image = requireNotNull(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/event-quest-overlay-live-005412.png",
            ),
        ).use(ImageIO::read)
        assertTrue(StartupQuestOverlayVisualClassifier.isQuestOverlay(image))
        assertEquals("EVENT_QUEST_OVERLAY", UpstreamScreenStateRecovery.classifyImageForTest("", image))

        // This is the exact evidence emitted by the upstream structural
        // classifier in the correlated production run. It is deliberately not
        // modalVisible: the live overlay frame is not always a centered modal.
        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = "EVENT_QUEST_OVERLAY",
            mode = "HUB",
            confidence = 96,
            evidence = "event-quest-overlay-structural-visual",
            pid = 33_644L,
            hwnd = "native@0x60c32",
            screenshot = "event-quest-overlay-live-005412.png",
            perceptualFingerprint = 0x005412L,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = false,
            foregroundConfirmed = true,
        )
        val watchdog = BetaCandidateScreenWatchdog()
        val first = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = 0L,
            observation = observation,
            rememberAuthorizedObservation = true,
        ).copy(working = true, paused = false)
        assertTrue(
            first.allowExtendedMissingObservationGrace,
            "the exact structural Event Quest identity must retain the bounded focus/capture grace",
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(first).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT,
            watchdog.observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(1L, observation)
                    .copy(working = true, paused = false),
            ).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT_UNCERTAIN,
            watchdog.observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(119_999L, null)
                    .copy(working = true, paused = false),
            ).action,
        )
        val restart = watchdog.observe(
            BetaScreenRecoveryService.candidateSnapshotForTest(120_000L, null)
                .copy(working = true, paused = false),
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            restart.action,
            "the retained structural Event Quest identity must reach the 120s watchdog boundary",
        )

        var dispatches = 0
        assertTrue(
            BetaScreenRecoveryService.dispatchCandidateRestartForTest(
                decision = restart,
                observation = observation,
                currentPid = observation.pid,
                currentHwnd = observation.hwnd,
                currentWindowVerified = true,
                restartAction = { dispatches++ },
            ),
            "the production dispatch seam must accept the exact live structural identity",
        )
        assertEquals(1, dispatches)
        assertEquals(
            "pid-changed",
            BetaScreenRecoveryService.candidateRestartFenceReasonForDispatchTest(
                observation = observation,
                currentPid = observation.pid + 1,
                currentHwnd = observation.hwnd,
                currentWindowVerified = true,
            ),
            "a dead/replaced Hearthstone PID must veto reuse of the stale Event Quest identity",
        )
        assertFalse(
            BetaScreenRecoveryService.dispatchCandidateRestartForTest(
                decision = restart,
                observation = observation,
                currentPid = observation.pid + 1,
                currentHwnd = observation.hwnd,
                currentWindowVerified = true,
                restartAction = { dispatches++ },
            ),
        )
        assertEquals(1, dispatches, "the PID-mismatch fence must prevent a second restart dispatch")
    }

    @Test
    fun `live HUB chooser reaches the same bounded watchdog dispatch path`() {
        val image = requireNotNull(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/hub-mode-chooser-live-20261029-035630.png",
            ),
        ).use(ImageIO::read)
        val classification = requireNotNull(
            ScreenStateRecovery.classifyBetaCandidateVisualForTest(image, currentSessionReady = false),
        )
        assertEquals("TOURNAMENT", classification.screen)
        assertEquals("hub-mode-chooser-visual", classification.evidence)
        val observation = ScreenStateRecovery.FreshScreenObservation(
            screen = requireNotNull(classification.screen),
            mode = classification.mode,
            confidence = classification.confidence,
            evidence = classification.evidence,
            pid = 33_644L,
            hwnd = "native@0x60c32",
            screenshot = "hub-mode-chooser-live-20261029-035630.png",
            perceptualFingerprint = 0x035630L,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = true,
            modalVisible = false,
            foregroundConfirmed = true,
        )
        val watchdog = BetaCandidateScreenWatchdog()
        val first = BetaScreenRecoveryService.candidateSnapshotForTest(
            now = 0L,
            observation = observation,
            rememberAuthorizedObservation = true,
        ).copy(working = true, paused = false)
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(first).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(
                BetaScreenRecoveryService.candidateSnapshotForTest(120_000L, observation)
                    .copy(working = true, paused = false),
            ).action,
            "the fresh Hub chooser must preserve the existing 120s recovery behavior",
        )
    }

    @Test
    fun `pending mandatory mulligan uses production candidate restart seam at exact boundary`() {
        MulliganRankDispatchBarrier.beginCurrentGame()
        assertNotNull(MulliganRankDispatchBarrier.requireSurrender(1L))
        MandatoryRankSurrenderGuard.begin("beta-test-game")
        WarEx.inWar = true
        WarEx.war.currentPhase = WarPhaseEnum.REPLACE_CARD
        val frame = ScreenStateRecovery.FreshScreenObservation(
            screen = "MULLIGAN",
            mode = "TOURNAMENT",
            confidence = 96,
            evidence = "mandatory-rank-mulligan-visual",
            pid = 2524L,
            hwnd = "native@0x14e08cc",
            screenshot = "mandatory-rank-mulligan.png",
            perceptualFingerprint = 0xdeadbeefL,
            currentSessionReady = true,
            noActiveMatchmakingEvidence = true,
            hubModeChooserVisible = false,
            modalVisible = false,
            foregroundConfirmed = true,
        )
        val snapshot = BetaScreenRecoveryService.candidateSnapshotForTest(0L, frame)
            .copy(working = true, paused = false)
        assertTrue(snapshot.mandatoryRankSurrenderPending)
        val watchdog = BetaCandidateScreenWatchdog()
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(snapshot).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.WAIT,
            watchdog.observe(snapshot.copy(nowMs = 119_999L)).action,
        )
        val decision = watchdog.observe(snapshot.copy(nowMs = 120_000L))
        assertEquals(BetaCandidateScreenWatchdog.Action.RESTART, decision.action)
        var restarts = 0
        assertTrue(
            BetaScreenRecoveryService.dispatchCandidateRestartForTest(
                decision = decision,
                observation = frame,
                currentPid = 2524L,
                currentHwnd = "native@0x14e08cc",
                currentWindowVerified = true,
                restartAction = { restarts++ },
                inWarOverride = true,
            ),
        )
        assertEquals(1, restarts)
        assertEquals(
            "active-matchmaking-evidence",
            BetaScreenRecoveryService.candidateRestartFenceReasonForTest(
                frame.copy(noActiveMatchmakingEvidence = false),
                pidMatches = true,
                hwndMatches = true,
                currentWindowVerified = true,
                betaChannel = true,
                inWar = true,
            ),
        )
        assertEquals(
            "manual-pause",
            BetaScreenRecoveryService.candidateRestartFenceReasonForTest(
                frame,
                pidMatches = true,
                hwndMatches = true,
                currentWindowVerified = true,
                betaChannel = true,
                paused = true,
                inWar = true,
            ),
        )
    }

    @Test
    fun `start game error modal restarts only without queue game or pause evidence`() {
        val fixture = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/start-game-error-dialog-over-deck-selection.png"),
        ).use(ImageIO::read)
        val classification = UpstreamScreenStateRecovery.classifyFreshScreenForWatchdog(
            "发生错误 由于你的对手无法连接，游戏无法继续。请再试一次。确定",
            fixture,
        )
        val base = candidate(
            nowMs = 0L,
            screen = requireNotNull(classification.screen),
            dialogScreen = classification.screen,
            confidence = classification.confidence,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = true,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            BetaCandidateScreenWatchdog().run {
                observe(base)
                observe(base.copy(nowMs = 120_000L)).action
            },
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_MATCHMAKING,
            BetaCandidateScreenWatchdog().observe(base.copy(noActiveMatchmakingEvidence = false)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_GAME,
            BetaCandidateScreenWatchdog().observe(base.copy(inWar = true)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_MANUAL_PAUSE,
            BetaCandidateScreenWatchdog().observe(base.copy(paused = true)).action,
        )
    }

    @Test
    fun `empty-session stale input intent does not defer exact deck recovery while current queue evidence still fences`() {
        assertFalse(
            ScreenStateRecovery.hasCurrentCandidateMatchmakingEvidence(
                currentSessionReady = false,
                queueVisible = false,
                recentActiveScreen = false,
                shortEntryGuard = false,
                recentInputIntent = true,
            ),
            "a historical 15-minute input intent is not active queue proof when the current Power.log is empty",
        )
        assertTrue(
            ScreenStateRecovery.hasCurrentCandidateMatchmakingEvidence(
                currentSessionReady = false,
                queueVisible = true,
                recentActiveScreen = false,
                shortEntryGuard = false,
                recentInputIntent = true,
            ),
            "the current SEARCHING visual remains authoritative despite an empty Power.log",
        )
        assertTrue(
            ScreenStateRecovery.hasCurrentCandidateMatchmakingEvidence(
                currentSessionReady = false,
                queueVisible = false,
                recentActiveScreen = false,
                shortEntryGuard = true,
                recentInputIntent = true,
            ),
            "the short queue-entry race guard remains authoritative without a current session",
        )

        val watchdog = BetaCandidateScreenWatchdog()
        val candidate = BetaCandidateScreenWatchdog.Snapshot(
            nowMs = 0L,
            screen = "DECK_SELECTION",
            confidence = 100,
            captureConfirmed = true,
            foregroundConfirmed = true,
            pid = 42L,
            hwnd = "hwnd-42",
            foregroundIdentity = "hwnd-42",
            working = true,
            paused = false,
            inWar = false,
            mulligan = false,
            terminal = false,
            currentSessionReady = false,
            noActiveMatchmakingEvidence = true,
            allowHealthyScreenRecovery = true,
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(candidate).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(candidate.copy(nowMs = BetaCandidateScreenWatchdog.DEFAULT_STABLE_THRESHOLD_MS)).action,
            "the observable no-session deck flow reaches the existing serialized restart chain after two minutes",
        )
    }

    @Test
    fun `candidate restart is wired to the serialized close and canonical starter chain`() {
        val events = mutableListOf<String>()
        IdleWatchdogRestartSequence.dispatch(
            forceCloseClient = { events += "old-game-closed" },
            startStarterChain = { events += "canonical-starter-chain" },
        )
        assertEquals(listOf("old-game-closed", "canonical-starter-chain"), events)

        val moduleRoot = sourceRootFrom(Path.of(""))
        val service = Files.readString(
            moduleRoot.resolve("src/main/java/club/xiaojiawei/hsscript/status/BetaScreenRecoveryService.kt"),
        )
        val restartDecision = service.indexOf("BetaCandidateScreenWatchdog.Action.RESTART")
        val safetyFence = service.indexOf("candidateRestartStillSafe", restartDecision)
        val serializedRestart = service.indexOf("Core.restartFromIdleWatchdog(", safetyFence)
        assertTrue(
            restartDecision >= 0 && safetyFence > restartDecision && serializedRestart > safetyFence,
            "candidate recovery must pass the runtime fence before the serialized full restart",
        )
        assertTrue(
            service.contains("Core.restartFromIdleWatchdog(") &&
                service.contains("afterClientTerminated = {") &&
                service.contains("ActionDispatchGate.armBetaIdleWatchdogRestartHandoff(") &&
                service.contains("expectedPidStillAbsent") &&
                service.contains("restartGenerationMatches") &&
                service.contains("lifecycleStarted && BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL)"),
            "the candidate watchdog must arm the one-use handoff only after Core verifies the game close",
        )

        val reactorRoot = requireNotNull(moduleRoot.parent)
        assertEquals(moduleRoot, sourceRootFrom(moduleRoot), "module-root cwd must resolve to the app module")
        assertEquals(moduleRoot, sourceRootFrom(reactorRoot), "reactor-root cwd must resolve to the app module")
    }

    @Test
    fun `two minute terminal fallback keeps queue safety and uses the full Beta restart chain`() {
        val watchdog = BetaCandidateScreenWatchdog()
        val result = BetaCandidateScreenWatchdog.Snapshot(
            nowMs = 0L,
            screen = "RANK_PROGRESS_CONTINUATION",
            confidence = 100,
            captureConfirmed = true,
            foregroundConfirmed = true,
            pid = 42L,
            hwnd = "hwnd-42",
            foregroundIdentity = "hwnd-42",
            working = true,
            paused = false,
            inWar = false,
            mulligan = false,
            terminal = true,
            currentSessionReady = true,
            noActiveMatchmakingEvidence = true,
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(result).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(result.copy(nowMs = 120_000L)).action,
        )

        val queued = result.copy(
            screen = "MATCHMAKING",
            terminal = false,
            noActiveMatchmakingEvidence = false,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_MATCHMAKING,
            BetaCandidateScreenWatchdog().observe(queued).action,
        )

        val events = mutableListOf<String>()
        IdleWatchdogRestartSequence.dispatch(
            forceCloseClient = { events += "hearthstone-process-shutdown" },
            startStarterChain = { events += "beta-canonical-startup-and-matchmaking" },
        )
        assertEquals(
            listOf("hearthstone-process-shutdown", "beta-canonical-startup-and-matchmaking"),
            events,
            "the threshold decision must enter the existing serialized full restart path",
        )

        val service = Files.readString(
            sourceRootFrom(Path.of("")).resolve(
                "src/main/java/club/xiaojiawei/hsscript/status/BetaScreenRecoveryService.kt",
            ),
        )
        assertTrue(
            service.contains("BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL)"),
            "candidate restart monitoring must be Beta-channel scoped",
        )
        val recovery = Files.readString(
            sourceRootFrom(Path.of("")).resolve(
                "src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt",
            ),
        )
        assertTrue(
            recovery.contains("stuckForMs = BetaCandidateScreenWatchdog.DEFAULT_STABLE_THRESHOLD_MS"),
            "the always-on candidate capture must use pre-session idle authority while Power.log is empty",
        )
        assertTrue(
            service.contains("observation.currentSessionReady"),
            "candidate restart must reject an active current session",
        )
        assertTrue(
            service.contains("pidMatches = observation != null && currentPid == observation.pid") &&
                service.contains("hwndMatches = observation != null && currentHwndText == observation.hwnd") &&
                service.contains("currentWindowVerified = currentWindowVerifiedOverride ?: (observation != null") &&
                service.contains("BetaCandidateRestartFencePolicy.rejectionReason"),
            "candidate restart must bind the exact current Beta Hearthstone PID/HWND before close",
        )
        val restartDecision = service.indexOf("BetaCandidateScreenWatchdog.Action.RESTART")
        val restart = service.indexOf("Core.restartFromIdleWatchdog(", restartDecision)
        assertTrue(
            service.contains("noActiveMatchmakingEvidence = observation?.noActiveMatchmakingEvidence == true") &&
                service.contains("PowerLogListener.hasCurrentGameTerminalInputFence()") &&
                Files.readString(sourceRootFrom(Path.of("")).resolve("src/main/java/club/xiaojiawei/hsscript/status/BetaCandidateRestartFencePolicy.kt"))
                    .contains("terminal-input-fence"),
            "Beta restart safety must reject active matchmaking evidence",
        )
        assertTrue(
            restartDecision >= 0 && restart > restartDecision,
            "Beta restart must dispatch only after the watchdog threshold decision",
        )
    }

    private fun sourceRootFrom(start: Path): Path {
        val marker = Path.of("src/main/java/club/xiaojiawei/hsscript/status/BetaScreenRecoveryService.kt")
        return generateSequence(start.toAbsolutePath().normalize()) { it.parent }
            .flatMap { candidate ->
                sequenceOf(candidate, candidate.resolve("hs-script-app"))
            }
            .distinct()
            .firstOrNull { Files.isRegularFile(it.resolve(marker)) }
            ?: error("Unable to locate BetaScreenRecoveryService.kt from ${start.toAbsolutePath()}")
    }

    @Test
    fun `same modal fingerprint survives a new client identity but remains bounded until healthy progress`() {
        val watchdog = BetaCandidateScreenWatchdog()
        val firstClient = candidate(
            nowMs = 0L,
            screen = "UNKNOWN",
            dialogScreen = null,
            confidence = 0,
            visualModalConfirmed = true,
            visualModalFingerprint = 0xCAFE,
            pid = 100L,
            hwnd = "hwnd-100",
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(firstClient).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(firstClient.copy(nowMs = 120_000L)).action,
        )

        val replacementClient = firstClient.copy(
            nowMs = 120_001L,
            pid = 101L,
            hwnd = "hwnd-101",
            foregroundIdentity = "hwnd-101",
        )
        val replacementBaseline = watchdog.observe(replacementClient)
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, replacementBaseline.action)
        assertEquals(1, replacementBaseline.restartCount, "PID replacement must preserve the semantic restart budget")

        assertEquals(
            BetaCandidateScreenWatchdog.Action.REARM,
            watchdog.observe(replacementClient.copy(nowMs = 240_002L)).action,
            "the two-minute timer must restart from the new client's fresh baseline",
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(replacementClient.copy(nowMs = 360_002L)).action,
        )

        val thirdClient = replacementClient.copy(
            nowMs = 360_003L,
            pid = 102L,
            hwnd = "hwnd-102",
            foregroundIdentity = "hwnd-102",
        )
        assertEquals(2, watchdog.observe(thirdClient).restartCount)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.REARM,
            watchdog.observe(thirdClient.copy(nowMs = 480_004L)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.EXHAUSTED,
            watchdog.observe(thirdClient.copy(nowMs = 600_004L)).action,
            "same semantic modal must stop at the restart budget even after PID changes",
        )

        val healthy = thirdClient.copy(
            nowMs = 600_005L,
            screen = "MATCHMAKING",
            visualModalConfirmed = false,
            visualModalFingerprint = null,
            confidence = 100,
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.DEFER_HEALTHY_SCREEN, watchdog.observe(healthy).action)
        val rearmedAfterHealthy = healthy.copy(
            nowMs = 720_005L,
            screen = "UNKNOWN",
            confidence = 0,
            visualModalConfirmed = true,
            visualModalFingerprint = 0xCAFE,
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(rearmedAfterHealthy).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(rearmedAfterHealthy.copy(nowMs = 840_005L)).action,
            "healthy progress must clear the previous exhaustion budget",
        )
    }

    @Test
    fun `alternating blocked modal fingerprints share one restart budget until healthy progress`() {
        val watchdog = BetaCandidateScreenWatchdog()
        val modalA = candidate(
            nowMs = 0L,
            screen = "UNKNOWN",
            dialogScreen = null,
            confidence = 0,
            visualModalConfirmed = true,
            visualModalFingerprint = 0xA0A0,
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.RESET_IDENTITY, watchdog.observe(modalA).action)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(modalA.copy(nowMs = 120_000L)).action,
        )

        val modalB = modalA.copy(nowMs = 120_001L, visualModalFingerprint = 0xB0B0)
        assertEquals(1, watchdog.observe(modalB).restartCount)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.REARM,
            watchdog.observe(modalB.copy(nowMs = 240_002L)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.RESTART,
            watchdog.observe(modalB.copy(nowMs = 360_002L)).action,
        )

        val modalAAgain = modalA.copy(nowMs = 360_003L)
        assertEquals(2, watchdog.observe(modalAAgain).restartCount)
        assertEquals(
            BetaCandidateScreenWatchdog.Action.REARM,
            watchdog.observe(modalAAgain.copy(nowMs = 480_004L)).action,
        )
        assertEquals(
            BetaCandidateScreenWatchdog.Action.EXHAUSTED,
            watchdog.observe(modalAAgain.copy(nowMs = 600_004L)).action,
            "blocked-candidate alternation must not evade the total restart cap",
        )
    }

    private fun candidate(
        nowMs: Long,
        screen: String,
        dialogScreen: String?,
        confidence: Int,
        visualModalConfirmed: Boolean = false,
        visualModalFingerprint: Long? = null,
        pid: Long = 42L,
        hwnd: String = "hwnd-1",
        currentSessionReady: Boolean = true,
        noActiveMatchmakingEvidence: Boolean = true,
    ) = BetaCandidateScreenWatchdog.Snapshot(
        nowMs = nowMs,
        screen = screen,
        dialogScreen = dialogScreen,
        visualModalConfirmed = visualModalConfirmed,
        visualModalFingerprint = visualModalFingerprint,
        confidence = confidence,
        captureConfirmed = true,
        foregroundConfirmed = true,
        pid = pid,
        hwnd = hwnd,
        foregroundIdentity = hwnd,
        working = true,
        paused = false,
        inWar = false,
        mulligan = false,
        terminal = false,
        currentSessionReady = currentSessionReady,
        noActiveMatchmakingEvidence = noActiveMatchmakingEvidence,
    )

    private fun modalFixture(background: Color, modalVariant: Int): BufferedImage =
        BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB).also { image ->
            image.createGraphics().also { graphics ->
                graphics.color = background
                graphics.fillRect(0, 0, image.width, image.height)
                val left = (image.width * 0.32).toInt()
                val top = (image.height * 0.39).toInt()
                val width = (image.width * 0.36).toInt()
                val height = (image.height * 0.23).toInt()
                graphics.color = Color(42, 42, 42)
                graphics.fillRect(left, top, width, height)
                for (column in 0 until 9) {
                    val stripeColor = if ((column + modalVariant) % 2 == 0) Color(224, 224, 224) else Color(62, 62, 62)
                    graphics.color = stripeColor
                    graphics.fillRect(left + 45 + column * 70, top + 55, 35, height - 110)
                }
                graphics.dispose()
            }
        }
}
