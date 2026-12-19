package club.xiaojiawei.hsscript.status

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.io.File
import javax.imageio.ImageIO
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import club.xiaojiawei.hsscript.strategy.mode.TournamentModeStrategy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.AfterTest

/** Replays exact Beta v4.16.897 captures through production result classifiers/policies. */
class Beta897ResultScreenLatencyIntegrationTest {
    private companion object {
        const val EXACT_MODAL_CONTINUE_OCR = "忌而继续"
    }

    private fun fixture(name: String) = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v897-latency/$name"),
    ).use(ImageIO::read)

    @AfterTest
    fun resetStartProof() = StartupInputReadiness.resetForTest()

    @Test
    fun `first authorized animation frame skips slow unknown OCR and waits without input`() {
        val image = fixture("terminal-animation-no-control.png")
        assertFalse(ScreenStateRecovery.continueControlVisibleForFixture(image))
        assertFalse(ScreenStateRecovery.hasCenteredModalPanel(image))
        assertTrue(ResultPageEvidencePolicy.shouldWaitForFreshFrameWithoutOcr(
            firstProbe = true,
            afterAcceptedClick = false,
            terminalProofValid = true,
            captureAuthorized = true,
            continueControlVisible = false,
            modalVisible = false,
        ))
        assertTrue(ResultPageEvidencePolicy.shouldWaitForFreshFrameWithoutOcr(
            firstProbe = false,
            afterAcceptedClick = false,
            terminalProofValid = true,
            captureAuthorized = true,
            continueControlVisible = false,
            modalVisible = false,
        ), "each authorized no-control animation frame should re-capture promptly without full-page OCR or input")
        assertFalse(ResultPageEvidencePolicy.shouldWaitForFreshFrameWithoutOcr(
            firstProbe = true,
            afterAcceptedClick = false,
            terminalProofValid = false,
            captureAuthorized = true,
            continueControlVisible = false,
            modalVisible = false,
        ))
        assertFalse(ResultPageEvidencePolicy.shouldWaitForFreshFrameWithoutOcr(
            firstProbe = true,
            afterAcceptedClick = false,
            terminalProofValid = true,
            captureAuthorized = false,
            continueControlVisible = false,
            modalVisible = false,
        ))
        assertFalse(ResultPageEvidencePolicy.shouldWaitForFreshFrameWithoutOcr(
            firstProbe = true,
            afterAcceptedClick = false,
            terminalProofValid = true,
            captureAuthorized = true,
            continueControlVisible = false,
            modalVisible = true,
        ))
    }

    @Test
    fun `fixture replay preserves continue authority modal blocking and fresh deck destination`() {
        val victory = fixture("victory-continue.png")
        assertTrue(ScreenStateRecovery.continueControlVisibleForFixture(victory))
        val quest = fixture("event-quest-modal.png")
        assertTrue(ScreenStateRecovery.hasCenteredModalPanel(quest))
        assertFalse(ResultPageEvidencePolicy.shouldWaitForFreshFrameWithoutOcr(
            firstProbe = true,
            afterAcceptedClick = false,
            terminalProofValid = true,
            captureAuthorized = true,
            continueControlVisible = false,
            modalVisible = ScreenStateRecovery.hasCenteredModalPanel(quest),
        ), "the quest modal keeps its OCR and reward-flow classifier")
        assertTrue(ResultPageEvidencePolicy.shouldWaitForFreshFrameWithoutOcr(
            firstProbe = false,
            afterAcceptedClick = true,
            terminalProofValid = true,
            captureAuthorized = true,
            continueControlVisible = false,
            modalVisible = true,
        ), "after an accepted Continue click, defer OCR for one fresh transition frame without dismissing the modal")
        assertFalse(ResultPageEvidencePolicy.shouldWaitForFreshFrameWithoutOcr(
            firstProbe = false,
            afterAcceptedClick = false,
            terminalProofValid = true,
            captureAuthorized = true,
            continueControlVisible = false,
            modalVisible = true,
        ), "a rejected click cannot authorize the post-click transition shortcut")
        assertTrue(ResultPageEvidencePolicy.looksLikeExactContinueControlText(EXACT_MODAL_CONTINUE_OCR))
        assertFalse(TerminalResultMenuOverlayPolicy.shouldBlockContinue(ResultScreenObservation(
            resultVisible = null,
            captureAuthorized = true,
            continueControlVisible = true,
            gameMenuOverlayVisible = true,
        )), "fresh authorized exact-ROI Continue must pass the generic modal fence")
        assertTrue(TerminalResultMenuOverlayPolicy.shouldBlockContinue(ResultScreenObservation(
            resultVisible = null,
            captureAuthorized = true,
            continueControlVisible = false,
            gameMenuOverlayVisible = true,
        )), "unrecognized modal must remain blocked")
        val deck = fixture("casual-deck-selection.png")
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(deck))
        assertFalse(ScreenStateRecovery.hasCenteredModalPanel(deck))
        assertEquals(ObservedTournamentMode.CASUAL, TournamentModeConfirmation.observeImageVisualOnly(deck).observedMode)
    }

    @Test
    fun `exact post click modal Continue ROI recognizes the captured action in one focused OCR pass`() {
        val modal = fixture("event-quest-modal.png")
        val chineseModel = javaClass.getResource("/resources/tessdata/chi_sim.traineddata")
            ?: error("missing Chinese Tesseract model")
        val tessData = File(chineseModel.toURI()).parentFile
        val startedAt = System.nanoTime()
        val text = ScreenStateRecovery.readResultContinuePromptForTest(modal, tessData)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue(text.contains("继续"), "focused ROI OCR should read the fixed modal control; text=$text")
        assertTrue(ResultPageEvidencePolicy.looksLikeExactContinueControlText(text))
        assertFalse(ResultPageEvidencePolicy.looksLikeExactContinueControlText("点击取消"))
        assertFalse(ResultPageEvidencePolicy.looksLikeExactContinueControlText("奖励内容继续查看"))
        assertTrue(elapsedMs <= 5_000L, "one exact Continue ROI pass took ${elapsedMs}ms")
    }

    @Test
    fun `replay reaches deck proof and the gated Start dispatch within ten seconds`() {
        val observer = Executors.newSingleThreadScheduledExecutor()
        val input = Executors.newSingleThreadScheduledExecutor()
        val probes = AtomicInteger()
        val dispatched = CountDownLatch(1)
        val destinationStopped = CountDownLatch(1)
        val startAccepted = CountDownLatch(1)
        val acceptedStart = AtomicInteger()
        val deckProofRecorded = AtomicBoolean(false)
        val deckProofPid = 49_897
        val deckProofHwnd = "beta-v897-casual-result-fixture"
        val startedAt = System.nanoTime()
        val controller = TerminalResultSequenceController(
            observerExecutor = observer,
            inputExecutor = input,
            initialInputCount = 0,
            initialRetryIntervalMillis = 0L,
            retryIntervalMillis = { 60_000L },
            observerIntervalMillis = 2_100L,
            monitorIntervalMillis = 10L,
            maxDurationMillis = 10_000L,
            observe = {
                when (probes.incrementAndGet()) {
                    1 -> {
                        assertFalse(ScreenStateRecovery.continueControlVisibleForFixture(fixture("terminal-animation-no-control.png")))
                        ResultScreenObservation(
                            null,
                            true,
                            ocrSkippedForFreshTransition = true,
                            capturedAtNanos = System.nanoTime(),
                        )
                    }
                    2 -> {
                        assertTrue(ScreenStateRecovery.continueControlVisibleForFixture(fixture("victory-continue.png")))
                        ResultScreenObservation(null, true, continueControlVisible = true, capturedAtNanos = System.nanoTime())
                    }
                    3 -> {
                        assertTrue(ScreenStateRecovery.hasCenteredModalPanel(fixture("event-quest-modal.png")))
                        ResultScreenObservation(
                            resultVisible = null,
                            captureAuthorized = true,
                            gameMenuOverlayVisible = true,
                            continueControlVisible = ResultPageEvidencePolicy.looksLikeExactContinueControlText(EXACT_MODAL_CONTINUE_OCR),
                            capturedAtNanos = System.nanoTime(),
                        )
                    }
                    else -> {
                        val deckImage = fixture("casual-deck-selection.png")
                        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(deckImage))
                        val observedMode = TournamentModeConfirmation.observeImageVisualOnly(deckImage).observedMode.name
                        deckProofRecorded.set(ResultDeckSelectionStartProofPolicy.record(
                            captureAuthorized = true,
                            captureAgeMs = 10,
                            pid = deckProofPid,
                            hwnd = deckProofHwnd,
                            confidence = 94,
                            evidence = "deck-selection-start-control-visual",
                            expectedMode = RunModeEnum.CASUAL.name,
                            observedMode = observedMode,
                            enabledStartVisible = true,
                            modalVisible = ScreenStateRecovery.hasCenteredModalPanel(deckImage),
                            now = System.currentTimeMillis(),
                        ))
                        ResultScreenObservation(
                        resultVisible = null,
                        captureAuthorized = true,
                        destinationScreen = "DECK_SELECTION",
                        destinationConfidence = 94,
                        capturedAtNanos = System.nanoTime(),
                        )
                    }
                }
            },
            terminalProofValid = { true },
            paused = { false },
            sameGame = { true },
            dispatchContinue = { _, _, _, markDispatch ->
                markDispatch()
                dispatched.countDown()
                TerminalResultSequenceController.DispatchOutcome(attempted = true, dispatchAccepted = true)
            },
            confirmDestination = { it.destinationScreen == "DECK_SELECTION" && deckProofRecorded.get() },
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
                    destinationStopped.countDown()
                    val deckImage = fixture("casual-deck-selection.png")
                    val accepted = TournamentModeStrategy.dispatchMatchmakingStartControlAfterFreshProof(
                        refreshProof = {
                            ScreenWatchdog.hasEnabledDeckSelectionStartButton(deckImage) && deckProofRecorded.get()
                        },
                        isAuthorized = {
                            StartupInputReadiness.isDeckSelectionStartReady(
                                deckProofPid,
                                deckProofHwnd,
                                System.currentTimeMillis(),
                            )
                        },
                        dispatchStartControl = { true },
                    )
                    if (accepted) {
                        acceptedStart.incrementAndGet()
                        startAccepted.countDown()
                    }
                }
            },
        )
        try {
            controller.start()
            assertTrue(dispatched.await(5, TimeUnit.SECONDS), "fresh victory and exact-ROI quest Continue frames may dispatch")
            assertTrue(destinationStopped.await(5, TimeUnit.SECONDS), "the next fresh destination proof must stop retries")
            assertTrue(startAccepted.await(5, TimeUnit.SECONDS), "the production Start gate must accept only after fresh deck confirmation")
            assertEquals(1, acceptedStart.get())
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue(elapsedMs <= 10_000L, "terminal-to-deck-confirmation-and-Start replay took ${elapsedMs}ms")
            assertEquals(2, controller.snapshot().inputs, "only the two recognized fresh Continue controls dispatch")
        } finally {
            controller.cancel("test-cleanup")
            observer.shutdownNow()
            input.shutdownNow()
        }
    }
}
