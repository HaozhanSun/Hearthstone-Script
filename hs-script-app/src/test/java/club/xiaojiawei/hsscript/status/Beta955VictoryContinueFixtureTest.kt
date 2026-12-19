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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Replay the exact v4.16.955 authoritative-win frame that recovery classified UNKNOWN. */
class Beta955VictoryContinueFixtureTest {
    private fun fixture(): BufferedImage = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v955-victory-unknown/victory-continue.png"),
    ).use(ImageIO::read)

    @Test
    fun `exact post-win frame exposes its production visual signature`() {
        val image = fixture()
        val visual = assertNotNull(ScreenStateRecovery.fastResultVisualForFixture(image),
            ScreenStateRecovery.resultVisualEvidenceForFixture(image))
        assertEquals(true, visual.resultVisible, ScreenStateRecovery.resultVisualEvidenceForFixture(image))
        assertTrue(visual.continueControlVisible)
        assertFalse(visual.rankProgressVisible)
        assertTrue(ResultPageEvidencePolicy.mayDispatchContinue(
            resultVisualVisible = visual.resultVisible,
            rankProgressVisible = visual.rankProgressVisible,
            exactContinueLabelVisible = false,
        ))
    }

    @Test
    fun `production consumer advances exact fresh Victory frame only with terminal proof`() {
        val image = fixture()
        val visual = assertNotNull(ScreenStateRecovery.fastResultVisualForFixture(image))
        val observer = Executors.newSingleThreadScheduledExecutor()
        val input = Executors.newSingleThreadScheduledExecutor()
        val dispatches = AtomicInteger()
        val dispatched = CountDownLatch(1)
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
            assertTrue(dispatched.await(2, TimeUnit.SECONDS), "fresh v955 Victory evidence must reach Continue")
            assertEquals(1, dispatches.get())
        } finally {
            controller.cancel("test-cleanup")
            observer.shutdownNow()
            input.shutdownNow()
        }
    }

    @Test
    fun `matching Victory art without authoritative terminal proof remains no input`() {
        val image = fixture()
        val visual = assertNotNull(ScreenStateRecovery.fastResultVisualForFixture(image))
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
            maxDurationMillis = 300L,
            observe = {
                ResultScreenObservation(
                    resultVisible = visual.resultVisible,
                    captureAuthorized = true,
                    visualOnlyResultEvidence = true,
                    continueControlVisible = visual.continueControlVisible,
                    capturedAtNanos = System.nanoTime(),
                )
            },
            terminalProofValid = { false },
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
            Thread.sleep(150L)
            assertEquals(0, dispatches.get(), "unproven terminal state must remain NO_INPUT")
        } finally {
            controller.cancel("test-cleanup")
            observer.shutdownNow()
            input.shutdownNow()
        }
    }
}
