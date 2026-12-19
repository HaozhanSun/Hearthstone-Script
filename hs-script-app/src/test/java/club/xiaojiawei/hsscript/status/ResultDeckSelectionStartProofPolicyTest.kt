package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

class ResultDeckSelectionStartProofPolicyTest {
    @AfterEach
    fun resetProof() = StartupInputReadiness.resetForTest()

    @Test
    fun `fresh authorized exact Wild deck destination records Start proof for immediate queue continuation`() {
        val image = fixture("/offline-ocr/screen-recovery/wild-deck-selection-live-20261030-030308.png")
        val mode = TournamentModeConfirmation.observeImageVisualOnly(image)
        assertEquals(ObservedTournamentMode.WILD, mode.observedMode)
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(image))

        val recorded = ResultDeckSelectionStartProofPolicy.record(
            captureAuthorized = true,
            captureAgeMs = 25,
            pid = 40_020,
            hwnd = "exact-game-window",
            confidence = 100,
            evidence = "deck-selection-title",
            expectedMode = RunModeEnum.WILD.name,
            observedMode = mode.observedMode.name,
            enabledStartVisible = true,
            modalVisible = false,
            now = 10_000L,
        )

        assertTrue(recorded)
        assertTrue(StartupInputReadiness.isDeckSelectionStartReady(40_020, "exact-game-window", 10_001L))
        assertTrue(
            ActionDispatchGate.allowForState(
                action = "matchmaking.start",
                paused = false,
                working = true,
                currentSessionReady = false,
                freshDeckSelectionStartReady = true,
            ),
            "fresh result-screen proof should let the existing post-result queue continuation reach its normal dispatch gates",
        )
        assertTrue(
            TerminalCleanupQueueResumePolicy.shouldResume(
                destinationScreen = "DECK_SELECTION",
                destinationConfirmed = true,
                working = true,
                paused = false,
                inWar = false,
                mandatoryRankSurrenderPending = false,
                terminalCleanupPending = false,
                deckStrategyReady = true,
            ),
            "fresh screen proof does not bypass the independent terminal-cleanup/rank workflow gate",
        )
    }

    @Test
    fun `transitional UNKNOWN result frame does not erase selected mode before fresh deck proof`() {
        val pid = 40_020
        val hwnd = "exact-game-window"
        StartupInputReadiness.recordSelectedTournamentMode(pid, hwnd, "WILD", now = 40_000L)

        // The result-page destination probe can race the deck screen and see
        // UNKNOWN with no enabled Start control. It must clear only its
        // transient screen proof, not the independently selected mode.
        assertFalse(ResultDeckSelectionStartProofPolicy.record(
            captureAuthorized = true,
            captureAgeMs = 10,
            pid = pid,
            hwnd = hwnd,
            confidence = 100,
            evidence = "deck-selection-title",
            expectedMode = "WILD",
            observedMode = "UNKNOWN",
            enabledStartVisible = false,
            modalVisible = false,
            now = 40_001L,
        ))
        assertTrue(StartupInputReadiness.hasSelectedTournamentModeStartPermit(
            pid, hwnd, "WILD", 40_002L,
        ), "an incomplete transition frame must preserve same-window mode authority")

        // The later screen-recovery frame has the exact deck-selection and
        // enabled Start control, while OCR still returns UNKNOWN.
        assertTrue(ResultDeckSelectionStartProofPolicy.record(
            captureAuthorized = true,
            captureAgeMs = 10,
            pid = pid,
            hwnd = hwnd,
            confidence = 94,
            evidence = "deck-selection-start-control-visual",
            expectedMode = "WILD",
            observedMode = "UNKNOWN",
            enabledStartVisible = true,
            modalVisible = false,
            now = 40_003L,
        ))
        assertTrue(StartupInputReadiness.isDeckSelectionStartReady(pid, hwnd, 40_004L))
        assertTrue(
            ActionDispatchGate.allowForState(
                action = "matchmaking.start",
                paused = false,
                working = true,
                currentSessionReady = false,
                freshDeckSelectionStartReady = StartupInputReadiness.isDeckSelectionStartReady(
                    pid, hwnd, 40_004L,
                ),
                selectedModeStartPermitValid = StartupInputReadiness.hasSelectedTournamentModeStartPermit(
                    pid, hwnd, "WILD", 40_004L,
                ),
            ),
            "the result-destination transition must reach the real Start dispatch gate after fresh proof",
        )
    }

    @Test
    fun `contradictory observed mode still clears selected mode permit`() {
        val pid = 40_020
        val hwnd = "exact-game-window"
        StartupInputReadiness.recordSelectedTournamentMode(pid, hwnd, "WILD", now = 41_000L)
        assertFalse(ResultDeckSelectionStartProofPolicy.record(
            captureAuthorized = true,
            captureAgeMs = 10,
            pid = pid,
            hwnd = hwnd,
            confidence = 100,
            evidence = "deck-selection-title",
            expectedMode = "WILD",
            observedMode = "STANDARD",
            enabledStartVisible = true,
            modalVisible = false,
            now = 41_001L,
        ))
        assertFalse(StartupInputReadiness.hasSelectedTournamentModeStartPermit(
            pid, hwnd, "WILD", 41_002L,
        ), "a positive opposite-mode observation remains a hard safety veto")
    }

    @Test
    fun `both production result consumers preserve transition authority and reach Start gate`() {
        val image = fixture("/offline-ocr/screen-recovery/deck-selection-screen.png")
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(image))
        val consumers = listOf(
            "screen-state" to { pid: Int, hwnd: String, capturedAtNanos: Long, modal: Boolean, observed: String ->
                ScreenStateRecovery.recordResultDeckSelectionStartProofForTest(
                    image, capturedAtNanos, pid, hwnd, true, modal,
                    observedModeOverride = observed,
                    expectedModeOverride = "WILD",
                )
            },
            "upstream" to { pid: Int, hwnd: String, capturedAtNanos: Long, modal: Boolean, observed: String ->
                UpstreamScreenStateRecovery.recordResultDeckSelectionStartProofForTest(
                    image, capturedAtNanos, pid, hwnd, true, modal,
                    observedModeOverride = observed,
                    expectedModeOverride = "WILD",
                )
            },
        )

        consumers.forEachIndexed { index, (name, consumer) ->
            StartupInputReadiness.resetForTest()
            val pid = 41_000 + index
            val hwnd = "result-consumer-$name"
            try {
                val now = System.currentTimeMillis()
                StartupInputReadiness.recordSelectedTournamentMode(pid, hwnd, "WILD", now)
                assertFalse(
                    consumer(pid, hwnd, System.nanoTime() - 1_000_000L, true, "UNKNOWN"),
                    "$name must reject the incomplete transition frame",
                )
                assertTrue(
                    StartupInputReadiness.hasSelectedTournamentModeStartPermit(pid, hwnd, "WILD"),
                    "$name must preserve selected mode through transition frame",
                )
                assertTrue(
                    consumer(pid, hwnd, System.nanoTime() - 1_000_000L, false, "UNKNOWN"),
                    "$name must record the next fresh exact deck/Start frame",
                )
                assertTrue(
                    ActionDispatchGate.allowForState(
                        action = "matchmaking.start",
                        paused = false,
                        working = true,
                        currentSessionReady = false,
                        freshDeckSelectionStartReady = StartupInputReadiness.isDeckSelectionStartReady(pid, hwnd),
                        selectedModeStartPermitValid = StartupInputReadiness.hasSelectedTournamentModeStartPermit(
                            pid, hwnd, "WILD",
                        ),
                    ),
                    "$name consumer must reach the real Start gate",
                )

                StartupInputReadiness.resetForTest()
                StartupInputReadiness.recordSelectedTournamentMode(
                    pid, hwnd, "WILD", System.currentTimeMillis() -
                        StartupInputReadiness.SELECTED_MODE_START_PERMIT_MAX_AGE_MS - 1,
                )
                assertFalse(
                    consumer(pid, hwnd, System.nanoTime() - 1_000_000L, false, "UNKNOWN"),
                    "$name must reject an expired selected-mode permit",
                )

                StartupInputReadiness.resetForTest()
                StartupInputReadiness.recordSelectedTournamentMode(pid, hwnd, "WILD")
                assertFalse(
                    consumer(pid, "$hwnd-changed", System.nanoTime() - 1_000_000L, false, "UNKNOWN"),
                    "$name must reject a changed window identity",
                )

                StartupInputReadiness.resetForTest()
                StartupInputReadiness.recordSelectedTournamentMode(pid, hwnd, "WILD")
                assertFalse(
                    consumer(pid, hwnd, System.nanoTime() - 1_000_000L, false, "STANDARD"),
                    "$name must reject a positively observed opposite mode",
                )
                assertFalse(
                    StartupInputReadiness.hasSelectedTournamentModeStartPermit(pid, hwnd, "WILD"),
                    "$name must clear selected mode after an opposite-mode veto",
                )
            } finally {
                StartupInputReadiness.resetForTest()
            }
        }
    }

    @Test
    fun `both production result consumers accept fresh Casual deck proof`() {
        val image = fixture("/offline-ocr/screen-recovery/casual-deck-selection-live-20261128-214244.png")
        assertEquals(ObservedTournamentMode.CASUAL, TournamentModeConfirmation.observeImageVisualOnly(image).observedMode)
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(image))
        val consumers = listOf(
            "screen-state" to { pid: Int, hwnd: String ->
                ScreenStateRecovery.recordResultDeckSelectionStartProofForTest(
                    image, System.nanoTime() - 1_000_000L, pid, hwnd, true, false,
                    observedModeOverride = "CASUAL", expectedModeOverride = "CASUAL",
                )
            },
            "upstream" to { pid: Int, hwnd: String ->
                UpstreamScreenStateRecovery.recordResultDeckSelectionStartProofForTest(
                    image, System.nanoTime() - 1_000_000L, pid, hwnd, true, false,
                    observedModeOverride = "CASUAL", expectedModeOverride = "CASUAL",
                )
            },
        )

        consumers.forEachIndexed { index, (name, consumer) ->
            StartupInputReadiness.resetForTest()
            try {
                val pid = 42_000 + index
                val hwnd = "casual-result-consumer-$name"
                assertTrue(consumer(pid, hwnd), "$name must record fresh exact Casual deck proof")
                assertTrue(
                    StartupInputReadiness.isDeckSelectionStartReady(pid, hwnd),
                    "$name must expose the proof to the real Start gate",
                )
            } finally {
                StartupInputReadiness.resetForTest()
            }
        }
    }

    @Test
    fun `stale unauthorized unknown and opposite mode result frames cannot leave Start proof`() {
        assertFalse(record(
            captureAuthorized = true,
            captureAgeMs = ResultDeckSelectionStartProofPolicy.MAX_CAPTURE_AGE_MS + 1,
            now = 20_000L,
        ))
        assertFalse(StartupInputReadiness.isDeckSelectionStartReady(40_020, "exact-game-window", 20_001L))

        assertFalse(record(
            captureAuthorized = false,
            captureAgeMs = 10,
            now = 20_000L,
        ))
        assertFalse(record(
            captureAuthorized = true,
            captureAgeMs = 10,
            observedMode = "UNKNOWN",
            now = 20_000L,
        ))
        val standardImage = fixture("/offline-ocr/screen-recovery/standard-deck-selection-live-20261029-040056.png")
        val observedStandard = TournamentModeConfirmation.observeImageVisualOnly(standardImage)
        assertEquals(ObservedTournamentMode.STANDARD, observedStandard.observedMode)
        assertFalse(record(
            captureAuthorized = true,
            captureAgeMs = 10,
            observedMode = observedStandard.observedMode.name,
            now = 20_000L,
        ))

        val unknownImage = BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB)
        val observedUnknown = TournamentModeConfirmation.observeImageVisualOnly(unknownImage)
        assertEquals(ObservedTournamentMode.UNKNOWN, observedUnknown.observedMode)
        assertFalse(record(
            captureAuthorized = true,
            captureAgeMs = 10,
            observedMode = observedUnknown.observedMode.name,
            now = 20_000L,
        ))
        assertFalse(StartupInputReadiness.isDeckSelectionStartReady(40_020, "exact-game-window", 20_001L))
    }

    @Test
    fun `modal or disabled Start control invalidates result page readiness`() {
        assertFalse(record(
            captureAuthorized = true,
            captureAgeMs = 10,
            modalVisible = true,
            now = 30_000L,
        ))
        assertFalse(record(
            captureAuthorized = true,
            captureAgeMs = 10,
            enabledStartVisible = false,
            now = 30_000L,
        ))
        assertFalse(StartupInputReadiness.isDeckSelectionStartReady(40_020, "exact-game-window", 30_001L))
    }

    @Test
    fun `both result probe implementations derive proof from their own authorized fresh deck frame`() {
        val root = moduleRoot()
        val local = Files.readString(root.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "status", "ScreenStateRecovery.kt",
        )))
        val upstream = Files.readString(root.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "status", "UpstreamScreenStateRecovery.kt",
        )))

        assertTrue(local.contains("recordResultDeckSelectionStartProof(") &&
            local.contains("pid = capture.evidence.target?.processId") &&
            local.contains("captureAuthorized = true"),
        )
        assertTrue(upstream.contains("recordResultDeckSelectionStartProof(") &&
            upstream.contains("pid = authorizedCapture.capture.processId.toInt()") &&
            upstream.contains("captureAuthorized = authorizedCapture.foregroundVerified"),
        )
        assertTrue(local.contains("TournamentModeConfirmation.observeImageVisualOnly(image)"))
        assertTrue(upstream.contains("TournamentModeConfirmation.observeImageVisualOnly(image)"))
    }

    private fun fixture(path: String) = ImageIO.read(requireNotNull(javaClass.getResourceAsStream(path)))

    private fun moduleRoot(): Path = listOf(Path.of("."), Path.of("hs-script-app")).first {
        Files.isRegularFile(it.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "status", "ScreenStateRecovery.kt",
        )))
    }

    private fun record(
        captureAuthorized: Boolean,
        captureAgeMs: Long,
        expectedMode: String = RunModeEnum.WILD.name,
        observedMode: String = RunModeEnum.WILD.name,
        enabledStartVisible: Boolean = true,
        modalVisible: Boolean = false,
        now: Long,
    ) = ResultDeckSelectionStartProofPolicy.record(
        captureAuthorized = captureAuthorized,
        captureAgeMs = captureAgeMs,
        pid = 40_020,
        hwnd = "exact-game-window",
        confidence = 100,
        evidence = "deck-selection-title",
        expectedMode = expectedMode,
        observedMode = observedMode,
        enabledStartVisible = enabledStartVisible,
        modalVisible = modalVisible,
        now = now,
    )
}
