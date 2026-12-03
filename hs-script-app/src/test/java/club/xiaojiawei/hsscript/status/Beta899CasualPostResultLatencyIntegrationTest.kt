package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.strategy.mode.TournamentModeStrategy
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Casual-only replay of the v899 live terminal, lock-contention, and fresh deck-proof path. */
class Beta899CasualPostResultLatencyIntegrationTest {
    private fun fixture(name: String) = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v899-casual/$name"),
    ).use(ImageIO::read)

    @AfterTest
    fun resetStartProof() = StartupInputReadiness.resetForTest()

    @Test
    fun `v899 terminal board lower-center light band cannot authorize a Continue click`() {
        val board = fixture("terminal-board-no-continue.png")
        val visual = ScreenStateRecovery.fastResultVisualForFixture(board)
            ?: ResultPageEvidencePolicy.FastVisualObservation(
                resultVisible = null,
                rankProgressVisible = false,
                continueControlVisible = true,
            )
        // The live authorized capture at 12:08:30 returned UNKNOWN with continueBand=true,
        // although this pre-result terminal board screenshot has no visible Continue text.
        assertTrue(visual.continueControlVisible)
        val chineseModel = javaClass.getResource("/resources/tessdata/chi_sim.traineddata")
            ?: error("missing Chinese Tesseract model")
        val text = ScreenStateRecovery.readResultContinuePromptForTest(board, File(chineseModel.toURI()).parentFile)
        assertFalse(ResultPageEvidencePolicy.looksLikeExactContinueControlText(text), "gameplay OCR=$text")
        assertFalse(ResultPageEvidencePolicy.mayDispatchContinue(
            visual.resultVisible,
            visual.rankProgressVisible,
            exactContinueLabelVisible = false,
        ))
        assertTrue(ResultPageEvidencePolicy.mayDispatchContinue(
            visual.resultVisible,
            visual.rankProgressVisible,
            exactContinueLabelVisible = true,
        ), "only the exact fixed-ROI Continue label can authorize UNKNOWN visual state")
    }

    @Test
    fun `slow destination OCR is bypassed and deck page stays blocked until fresh Start proof`() {
        val deck = fixture("casual-deck.png")
        val resultVisual = ScreenStateRecovery.fastResultVisualForFixture(deck)
        assertEquals(null, resultVisual, "a deck destination must not carry a result Continue signature")
        val mode = TournamentModeConfirmation.observeImageVisualOnly(deck).observedMode.name
        assertEquals(RunModeEnum.CASUAL.name, mode)
        val fastDestination = ResultDeckSelectionStartProofPolicy.fastVisualEvidence(
            image = deck,
            expectedMode = RunModeEnum.CASUAL.name,
            modalVisible = false,
            continueControlVisible = false,
        )
        assertTrue(fastDestination != null, "exact mode title plus enabled Start should avoid multi-ROI OCR")
        assertEquals(ResultDeckSelectionStartProofPolicy.FAST_VISUAL_EVIDENCE, fastDestination?.evidence)
        assertFalse(ResultDeckSelectionStartProofPolicy.fastVisualEvidence(
            image = deck,
            expectedMode = RunModeEnum.WILD.name,
            modalVisible = false,
            continueControlVisible = false,
        ) != null, "a wrong configured mode must not become a destination")
        assertFalse(ResultDeckSelectionStartProofPolicy.fastVisualEvidence(
            image = deck,
            expectedMode = RunModeEnum.CASUAL.name,
            modalVisible = true,
            continueControlVisible = false,
        ) != null, "a modal-covered Start control cannot prove the destination")

        val pageDispatches = AtomicInteger()
        val startDispatches = AtomicInteger()
        val beforeProof = TournamentModeStrategy.dispatchDeckSelectionRecovery(
            freshStartProofReady = false,
            strategyId = "casual-result-fast-path",
            runMode = RunModeEnum.CASUAL,
            deckSlot = 1,
            selectDeck = { pageDispatches.incrementAndGet(); true },
            waitAfterSelection = { error("no wait before fresh proof") },
            startMatching = { startDispatches.incrementAndGet() },
        )
        assertFalse(beforeProof)
        assertEquals(0, pageDispatches.get(), "the old premature deck-page attempt must fail closed")
        assertEquals(0, startDispatches.get())

        assertTrue(ScreenStateRecovery.recordResultDeckSelectionStartProofForTest(
            image = deck,
            capturedAtNanos = System.nanoTime(),
            pid = 89_903,
            hwnd = "beta-v899-casual-result-fast-path",
            captureAuthorized = true,
            modalVisible = false,
            confidence = requireNotNull(fastDestination).confidence,
            evidence = fastDestination.evidence,
            observedModeOverride = RunModeEnum.CASUAL.name,
            expectedModeOverride = RunModeEnum.CASUAL.name,
        ))
        val afterProof = TournamentModeStrategy.dispatchDeckSelectionRecovery(
            freshStartProofReady = StartupInputReadiness.isDeckSelectionStartReady(
                89_903,
                "beta-v899-casual-result-fast-path",
                System.currentTimeMillis(),
            ),
            strategyId = "casual-result-fast-path",
            runMode = RunModeEnum.CASUAL,
            deckSlot = 1,
            selectDeck = { pageDispatches.incrementAndGet(); true },
            waitAfterSelection = {},
            startMatching = { startDispatches.incrementAndGet() },
        )
        assertTrue(afterProof)
        assertEquals(1, pageDispatches.get())
        assertEquals(1, startDispatches.get())
    }

    @Test
    fun `v902 fresh win frame recognizes the visible localized Continue control`() {
        val win = javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v902-casual/casual-win-click-to-continue.png")
            ?.use(ImageIO::read) ?: error("missing exact v902 fresh win frame")
        assertTrue(ScreenStateRecovery.continueControlVisibleForFixture(win),
            ScreenStateRecovery.resultVisualEvidenceForFixture(win))
        val visual = ScreenStateRecovery.fastResultVisualForFixture(win)
        assertEquals(true, visual?.resultVisible, "measured v902 victory plaque=${ScreenStateRecovery.resultVisualEvidenceForFixture(win)}")
        val tessData = javaClass.getResource("/resources/tessdata/chi_sim.traineddata")
            ?: error("missing Chinese Tesseract model")
        val prompt = ScreenStateRecovery.readResultContinuePromptForTest(win, File(tessData.toURI()).parentFile)
        val exactContinueLabel = ResultPageEvidencePolicy.looksLikeExactContinueControlText(prompt)
        assertFalse(exactContinueLabel, "v902 Chinese glyphs are misread by the fixed-ROI OCR: $prompt")
        assertTrue(ResultPageEvidencePolicy.mayDispatchContinue(
            resultVisualVisible = visual?.resultVisible,
            rankProgressVisible = visual?.rankProgressVisible ?: false,
            exactContinueLabelVisible = exactContinueLabel,
        ), "the measured four-region victory plaque plus fresh Continue band recovers this frame despite OCR glyph errors")
    }

    @Test
    fun `bounded lock wait and fresh Casual deck proof reach accepted Start within ten seconds`() {
        val observer = Executors.newSingleThreadScheduledExecutor()
        val input = Executors.newSingleThreadScheduledExecutor()
        val calls = AtomicInteger()
        val continueDispatches = AtomicInteger()
        val dispatchedPages = ConcurrentLinkedQueue<TerminalResultSequenceController.Page>()
        val acceptedStart = AtomicBoolean(false)
        val deckProofRecorded = AtomicBoolean(false)
        val startReached = CountDownLatch(1)
        val proofPid = 89_903
        val proofHwnd = "beta-v899-casual-result-lock-fixture"
        val deck = fixture("casual-deck.png")
        val startedAt = System.nanoTime()
        val controller = TerminalResultSequenceController(
            observerExecutor = observer,
            inputExecutor = input,
            initialInputCount = 0,
            initialRetryIntervalMillis = 0L,
            retryIntervalMillis = { 2_000L },
            // Production waits at least two seconds after an accepted click before a fresh transition frame.
            observerIntervalMillis = 2_100L,
            monitorIntervalMillis = 10L,
            maxDurationMillis = 10_000L,
            observe = {
                when (calls.incrementAndGet()) {
                    1 -> ResultScreenObservation(
                        resultVisible = null, // v899 terminal animation: UNKNOWN, bright band alone is not actionable
                        captureAuthorized = true,
                        continueControlVisible = false,
                    )
                    2 -> ResultScreenObservation(null, captureAuthorized = false) // competing foreground capture held the lock
                    3 -> ResultScreenObservation(
                        resultVisible = true, // v899 12:13 authorized result-page visual
                        captureAuthorized = true,
                        continueControlVisible = true,
                    )
                    4 -> ResultScreenObservation(
                        resultVisible = true,
                        captureAuthorized = true,
                        rankProgressVisible = true,
                        continueControlVisible = true,
                    ) // preserve the required loss -> rank progression Continue
                    else -> {
                        val observedMode = TournamentModeConfirmation.observeImageVisualOnly(deck).observedMode.name
                        val recorded = ResultDeckSelectionStartProofPolicy.record(
                            captureAuthorized = true,
                            captureAgeMs = 10,
                            pid = proofPid,
                            hwnd = proofHwnd,
                            confidence = 95,
                            evidence = "deck-selection-start-control-visual",
                            expectedMode = RunModeEnum.CASUAL.name,
                            observedMode = observedMode,
                            enabledStartVisible = ScreenWatchdog.hasEnabledDeckSelectionStartButton(deck),
                            modalVisible = ScreenStateRecovery.hasCenteredModalPanel(deck),
                            now = System.currentTimeMillis(),
                        )
                        deckProofRecorded.set(recorded)
                        assertTrue(recorded)
                        ResultScreenObservation(
                            resultVisible = false,
                            captureAuthorized = true,
                            destinationScreen = "DECK_SELECTION",
                            destinationConfidence = 95,
                        )
                    }
                }
            },
            terminalProofValid = { true },
            paused = { false },
            sameGame = { true },
            dispatchContinue = { page, _, _, markDispatch ->
                markDispatch()
                continueDispatches.incrementAndGet()
                dispatchedPages += page
                TerminalResultSequenceController.DispatchOutcome(attempted = true, dispatchAccepted = true)
            },
            confirmDestination = { it.destinationScreen == "DECK_SELECTION" },
            onStopped = { reason, confirmed ->
                val resumeAllowed = TerminalCleanupQueueResumePolicy.shouldResume(
                    destinationScreen = "DECK_SELECTION",
                    destinationConfirmed = confirmed,
                    working = true,
                    paused = false,
                    inWar = false,
                    mandatoryRankSurrenderPending = false,
                    terminalCleanupPending = false,
                    deckStrategyReady = true,
                )
                if (reason == "destination-confirmed" && confirmed && resumeAllowed) {
                    val accepted = TournamentModeStrategy.dispatchMatchmakingStartControlAfterFreshProof(
                        refreshProof = {
                            ScreenWatchdog.hasEnabledDeckSelectionStartButton(deck) &&
                                deckProofRecorded.get()
                        },
                        isAuthorized = {
                            StartupInputReadiness.isDeckSelectionStartReady(
                                proofPid,
                                proofHwnd,
                                System.currentTimeMillis(),
                            )
                        },
                        dispatchStartControl = { true },
                    )
                    acceptedStart.set(accepted)
                    if (accepted) startReached.countDown()
                }
            },
        )
        try {
            controller.start()
            assertTrue(startReached.await(9, TimeUnit.SECONDS), "fresh Casual proof must reach the accepted Start consumer")
            assertEquals(2, continueDispatches.get(), "only the fresh defeat and rank frames may Continue")
            assertEquals(
                listOf(TerminalResultSequenceController.Page.DEFEAT, TerminalResultSequenceController.Page.RANK_PROGRESS),
                dispatchedPages.toList(),
            )
            assertTrue(acceptedStart.get())
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue(elapsedMs <= 10_000L, "terminal-to-accepted Start fixture replay took ${elapsedMs}ms")
        } finally {
            controller.cancel("test-cleanup")
            observer.shutdownNow()
            input.shutdownNow()
        }
    }
}
