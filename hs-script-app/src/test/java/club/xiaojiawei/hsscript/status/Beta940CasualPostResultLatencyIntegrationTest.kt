package club.xiaojiawei.hsscript.status

import java.awt.image.BufferedImage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Regression replay for the v4.16.940 result-to-next-Start latency trace. */
class Beta940CasualPostResultLatencyIntegrationTest {
    private fun fixture(): BufferedImage = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v940-casual/victory-continue.png"),
    ).use(ImageIO::read)

    @Test
    fun `v940 Victory fixture uses production visual authority and ROI OCR seam`() {
        val image = fixture()
        val visual = assertNotNull(ScreenStateRecovery.fastResultVisualForFixture(image),
            ScreenStateRecovery.resultVisualEvidenceForFixture(image))
        assertEquals(true, visual.resultVisible, ScreenStateRecovery.resultVisualEvidenceForFixture(image))
        assertTrue(visual.continueControlVisible)
        assertTrue(!visual.rankProgressVisible)
        val tessData = javaClass.getResource("/resources/tessdata/chi_sim.traineddata")
            ?: error("missing Chinese Tesseract model")
        val roiText = ScreenStateRecovery.readResultContinuePromptForTest(
            image,
            java.io.File(tessData.toURI()).parentFile,
        )
        assertTrue(roiText.isNotBlank(), "the exact Continue ROI must be exercised by the fixture replay")
        assertTrue(ResultPageEvidencePolicy.mayDispatchContinue(
            resultVisualVisible = visual.resultVisible,
            rankProgressVisible = visual.rankProgressVisible,
            exactContinueLabelVisible = false,
        ))
    }

    @Test
    fun `first four uncertain visual probes defer OCR without granting Continue input`() {
        for (probe in 1..4) {
            assertTrue(ResultPageEvidencePolicy.shouldDeferUnconfirmedFastVisualOcr(
                probeNumber = probe,
                afterAcceptedClick = false,
                terminalProofValid = true,
                captureAuthorized = true,
                resultVisible = null,
                rankProgressVisible = false,
                continueControlVisible = true,
            ))
        }
        assertTrue(!ResultPageEvidencePolicy.shouldDeferUnconfirmedFastVisualOcr(
            probeNumber = 5,
            afterAcceptedClick = false,
            terminalProofValid = true,
            captureAuthorized = true,
            resultVisible = null,
            rankProgressVisible = false,
            continueControlVisible = true,
        ))
        assertTrue(!ResultPageEvidencePolicy.shouldDeferUnconfirmedFastVisualOcr(
            probeNumber = 1,
            afterAcceptedClick = true,
            terminalProofValid = true,
            captureAuthorized = true,
            resultVisible = null,
            rankProgressVisible = false,
            continueControlVisible = true,
        ))
    }

    @Test
    fun `production result consumer reaches accepted Start within ten seconds after bounded defer`() {
        val image = fixture()
        val visual = assertNotNull(ScreenStateRecovery.fastResultVisualForFixture(image))
        val observer = Executors.newSingleThreadScheduledExecutor()
        val input = Executors.newSingleThreadScheduledExecutor()
        val calls = AtomicInteger()
        val continueDispatches = AtomicInteger()
        val acceptedStart = CountDownLatch(1)
        val startedAt = System.nanoTime()
        val controller = TerminalResultSequenceController(
            observerExecutor = observer,
            inputExecutor = input,
            initialInputCount = 0,
            initialRetryIntervalMillis = 0L,
            retryIntervalMillis = { 60_000L },
            observerIntervalMillis = 1_500L,
            monitorIntervalMillis = 10L,
            maxDurationMillis = 10_000L,
            observe = {
                when (val probe = calls.incrementAndGet()) {
                    in 1..4 -> {
                        assertTrue(ResultPageEvidencePolicy.shouldDeferUnconfirmedFastVisualOcr(
                            probeNumber = probe,
                            afterAcceptedClick = false,
                            terminalProofValid = true,
                            captureAuthorized = true,
                            resultVisible = null,
                            rankProgressVisible = false,
                            continueControlVisible = true,
                        ))
                        ResultScreenObservation(
                            resultVisible = null,
                            captureAuthorized = true,
                            continueControlVisible = false,
                            capturedAtNanos = System.nanoTime(),
                        )
                    }
                    5 -> ResultScreenObservation(
                        resultVisible = visual.resultVisible,
                        captureAuthorized = true,
                        visualOnlyResultEvidence = true,
                        continueControlVisible = visual.continueControlVisible,
                        capturedAtNanos = System.nanoTime(),
                    )
                    else -> ResultScreenObservation(
                        resultVisible = false,
                        captureAuthorized = true,
                        destinationScreen = "DECK_SELECTION",
                        destinationConfidence = 95,
                        capturedAtNanos = System.nanoTime(),
                    )
                }
            },
            terminalProofValid = { true },
            paused = { false },
            sameGame = { true },
            dispatchContinue = { _, _, _, _ ->
                continueDispatches.incrementAndGet()
                TerminalResultSequenceController.DispatchOutcome(attempted = true, dispatchAccepted = true)
            },
            confirmDestination = { true },
            onStopped = { reason, confirmed ->
                if (reason == "destination-confirmed" && confirmed) acceptedStart.countDown()
            },
        )
        try {
            controller.start()
            assertTrue(acceptedStart.await(9, TimeUnit.SECONDS),
                "bounded uncertain probes must reach destination/start: calls=${calls.get()} snapshot=${controller.snapshot()}")
            assertEquals(1, continueDispatches.get())
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt) <= 9_000L)
        } finally {
            controller.cancel("test-cleanup")
            observer.shutdownNow()
            input.shutdownNow()
        }
    }
}
