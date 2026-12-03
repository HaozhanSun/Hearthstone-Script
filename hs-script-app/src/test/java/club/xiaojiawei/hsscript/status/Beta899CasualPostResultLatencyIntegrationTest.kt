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
