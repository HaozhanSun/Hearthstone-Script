package club.xiaojiawei.hsscript.status

import java.awt.image.BufferedImage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Offline replay of the exact v4.16.938 post-win Continue deadlock capture. */
class Beta938PostWinContinueFixtureTest {
    private fun fixture(): BufferedImage = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v938-casual/victory-continue.png"),
    ).use(ImageIO::read)

    @Test
    fun `exact v938 Victory frame reaches production result authority`() {
        val image = fixture()
        val visual = assertNotNull(ScreenStateRecovery.fastResultVisualForFixture(image),
            ScreenStateRecovery.resultVisualEvidenceForFixture(image))
        assertEquals("RESULT", ScreenStateRecovery.classifyImageForResultFixture(image))
        assertEquals(true, visual.resultVisible)
        assertTrue(visual.continueControlVisible)
        assertFalse(visual.rankProgressVisible)
        val tessData = javaClass.getResource("/resources/tessdata/chi_sim.traineddata")
            ?: error("missing Chinese Tesseract model")
        val prompt = ScreenStateRecovery.readResultContinuePromptForTest(image, java.io.File(tessData.toURI()).parentFile)
        assertFalse(ResultPageEvidencePolicy.looksLikeExactContinueControlText(prompt),
            "v938 reproduces the live OCR miss; visual authority must carry this exact frame: $prompt")
        assertTrue(ResultPageEvidencePolicy.mayDispatchContinue(
            resultVisualVisible = visual.resultVisible,
            rankProgressVisible = visual.rankProgressVisible,
            exactContinueLabelVisible = false,
        ))
    }

    @Test
    fun `production Continue consumer dispatches once only with authoritative fresh v938 frame`() {
        val image = fixture()
        val visual = assertNotNull(ScreenStateRecovery.fastResultVisualForFixture(image))
        val observer = Executors.newSingleThreadScheduledExecutor()
        val input = Executors.newSingleThreadScheduledExecutor()
        val dispatched = CountDownLatch(1)
        val dispatches = AtomicInteger()
        val controller = TerminalResultSequenceController(
            observerExecutor = observer,
            inputExecutor = input,
            initialInputCount = 0,
            initialRetryIntervalMillis = 0L,
            retryIntervalMillis = { 60_000L },
            observerIntervalMillis = 1_500L,
            monitorIntervalMillis = 10L,
            maxDurationMillis = 5_000L,
            observe = {
                ResultScreenObservation(
                    resultVisible = visual.resultVisible,
                    captureAuthorized = true,
                    visualOnlyResultEvidence = true,
                    continueControlVisible = visual.continueControlVisible,
                    capturedAtNanos = System.nanoTime(),
                )
            },
            terminalProofValid = { true },
            paused = { false },
            sameGame = { true },
            dispatchContinue = { _, _, _, _ ->
                dispatches.incrementAndGet()
                dispatched.countDown()
                TerminalResultSequenceController.DispatchOutcome(attempted = true, dispatchAccepted = true)
            },
            confirmDestination = { false },
            onStopped = { _, _ -> },
        )
        try {
            controller.start()
            assertTrue(dispatched.await(2, TimeUnit.SECONDS), "fresh authoritative v938 frame must reach the Continue consumer")
            assertEquals(1, dispatches.get())
        } finally {
            controller.cancel("test-cleanup")
            observer.shutdownNow()
            input.shutdownNow()
        }
    }

    @Test
    fun `unknown or stale result evidence remains no-input`() {
        val observer = Executors.newSingleThreadScheduledExecutor()
        val input = Executors.newSingleThreadScheduledExecutor()
        val dispatches = AtomicInteger()
        val controller = TerminalResultSequenceController(
            observerExecutor = observer,
            inputExecutor = input,
            initialInputCount = 0,
            initialRetryIntervalMillis = 0L,
            retryIntervalMillis = { 60_000L },
            observerIntervalMillis = 1_500L,
            monitorIntervalMillis = 10L,
            maxDurationMillis = 500L,
            observe = {
                ResultScreenObservation(
                    resultVisible = null,
                    captureAuthorized = true,
                    continueControlVisible = false,
                    capturedAtNanos = System.nanoTime(),
                )
            },
            terminalProofValid = { true },
            paused = { false },
            sameGame = { true },
            dispatchContinue = { _, _, _, _ ->
                dispatches.incrementAndGet()
                TerminalResultSequenceController.DispatchOutcome(attempted = true, dispatchAccepted = true)
            },
            confirmDestination = { false },
            onStopped = { _, _ -> },
        )
        try {
            controller.start()
            Thread.sleep(250L)
            assertEquals(0, dispatches.get(), "unknown/stale visual evidence must remain NO_INPUT")
        } finally {
            controller.cancel("test-cleanup")
            observer.shutdownNow()
            input.shutdownNow()
        }
    }
}
