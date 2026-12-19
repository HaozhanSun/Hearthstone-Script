package club.xiaojiawei.hsscript.status

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Beta v974 stuck defeat: centerDark=.522 fell between the high-dark defeat
 * signature (.41..45) and the dark-board rank reward (.67..71), the exact
 * Continue ROI OCR garbled, and the observer zeroed the raw band.
 */
class Beta974DefeatContinueRecoveryTest {
    private fun fixtureMetrics(): Map<String, String> = requireNotNull(
        javaClass.getResourceAsStream(
            "/offline-ocr/result-flow/beta-v974-defeat/incident-evidence.txt",
        ),
    ).bufferedReader().use { reader ->
        reader.readLines().mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0 || line.startsWith("#")) null
            else line.substring(0, separator) to line.substring(separator + 1)
        }.toMap()
    }

    private fun fastVisual(
        continueGray: Double = 0.040,
        lowSaturation: Double = 0.49,
        centerDark: Double = 0.522,
        warm: Double = 0.41,
    ) = ResultPageEvidencePolicy.fastVisualObservation(
        continueGray, lowSaturation, centerDark, warm,
    )

    @Test
    fun `v974 defeat metrics fixture is a dispatch-authorized result`() {
        val fixture = fixtureMetrics()
        val visual = assertNotNull(fastVisual(
            continueGray = fixture.getValue("defeat.continueGrayLightRatio").toDouble(),
            lowSaturation = fixture.getValue("defeat.bannerLowSaturationRatio").toDouble(),
            centerDark = fixture.getValue("defeat.centerDarkRatio").toDouble(),
            warm = fixture.getValue("defeat.bannerWarmRatio").toDouble(),
        ))
        assertEquals(true, visual.resultVisible)
        assertFalse(visual.rankProgressVisible)
        assertTrue(visual.continueBandVisible)
        assertTrue(visual.continueDispatchAuthorized)
        // The garbled exact ROI label is no longer load-bearing for this frame.
        assertFalse(ResultPageEvidencePolicy.looksLikeExactContinueControlText(
            fixture.getValue("defeat.exactRoiOcrGarble"),
        ))
    }

    @Test
    fun `v974 defeat variant stays narrow on every region`() {
        // Center-dark gap on both sides of the new cluster remains UNKNOWN,
        // with the raw band preserved and dispatch withheld.
        for (centerDark in listOf(0.46, 0.49, 0.56, 0.60)) {
            val visual = assertNotNull(fastVisual(centerDark = centerDark))
            assertNull(visual.resultVisible, "centerDark=$centerDark")
            assertTrue(visual.continueBandVisible, "centerDark=$centerDark")
            assertFalse(visual.continueDispatchAuthorized, "centerDark=$centerDark")
        }
        for (visual in listOf(
            fastVisual(continueGray = 0.034),
            fastVisual(continueGray = 0.046),
            fastVisual(lowSaturation = 0.44),
            fastVisual(lowSaturation = 0.54),
            fastVisual(warm = 0.36),
            fastVisual(warm = 0.46),
        )) {
            val observation = assertNotNull(visual)
            assertNull(observation.resultVisible)
            assertFalse(observation.continueDispatchAuthorized)
        }
        assertNull(fastVisual(continueGray = 0.010), "no calibrated band, no fast observation")
    }

    @Test
    fun `terminal fuzzy ROI fallback is bounded to band and terminal observer`() {
        for (text in listOf("继续", "击继", "点去继续", "点击击继", "忌而继续", " 点 去 继 续 ")) {
            assertTrue(
                ResultPageEvidencePolicy.looksLikeTerminalFuzzyContinueControlText(
                    text, continueBandVisible = true, terminalObserver = true,
                ),
                text,
            )
        }
        for (text in listOf(
            "", "点击取消", "奖励内容继续查看", "继续查看", "奖励继续",
            "这是一个继续按钮啊", "关闭继续", "continue",
        )) {
            assertFalse(
                ResultPageEvidencePolicy.looksLikeTerminalFuzzyContinueControlText(
                    text, continueBandVisible = true, terminalObserver = true,
                ),
                text,
            )
        }
        assertFalse(ResultPageEvidencePolicy.looksLikeTerminalFuzzyContinueControlText(
            "点去继续", continueBandVisible = false, terminalObserver = true,
        ), "raw band is required")
        assertFalse(ResultPageEvidencePolicy.looksLikeTerminalFuzzyContinueControlText(
            "点去继续", continueBandVisible = true, terminalObserver = false,
        ), "generic recovery must not use the fuzzy fallback")
        assertFalse(ResultPageEvidencePolicy.looksLikeResultText("点去继续"),
            "fuzzy ROI text is not generic terminal evidence")
    }

    @Test
    fun `raw band without dispatch authorization never reaches controller input`() {
        val visual = assertNotNull(fastVisual(centerDark = 0.46))
        val observation = ResultScreenObservation(
            resultVisible = visual.resultVisible,
            captureAuthorized = true,
            continueControlVisible = visual.continueBandVisible,
            continueBandVisible = visual.continueBandVisible,
            continueDispatchAuthorized = visual.continueDispatchAuthorized,
            capturedAtNanos = System.nanoTime(),
        )
        assertTrue(observation.continueBandVisible)
        assertFalse(TerminalResultSequenceTimingPolicy.actionable(
            observation, Long.MIN_VALUE, System.nanoTime(),
        ))
        assertEquals(0, runController(observation), "unauthorized band must remain NO_INPUT")
    }

    @Test
    fun `v974 observer observation dispatches defeat continue through controller`() {
        val visual = assertNotNull(fastVisual())
        val observation = ResultScreenObservation(
            resultVisible = visual.resultVisible,
            captureAuthorized = true,
            visualOnlyResultEvidence = true,
            continueControlVisible = visual.continueBandVisible,
            continueBandVisible = visual.continueBandVisible,
            continueDispatchAuthorized = visual.continueDispatchAuthorized,
            capturedAtNanos = System.nanoTime(),
        )
        assertEquals(1, runController(observation))
    }

    @Test
    fun `unknown visual with terminal fuzzy ROI dispatches through controller`() {
        val visual = assertNotNull(fastVisual(centerDark = 0.46))
        val fuzzy = ResultPageEvidencePolicy.looksLikeTerminalFuzzyContinueControlText(
            "点去继续",
            continueBandVisible = visual.continueBandVisible,
            terminalObserver = true,
        )
        val dispatchAuthorized = ResultPageEvidencePolicy.mayDispatchContinue(
            visual.resultVisible,
            visual.rankProgressVisible,
            exactContinueLabelVisible = false,
            terminalFuzzyContinueLabelVisible = fuzzy,
        )
        assertTrue(dispatchAuthorized)
        val observation = ResultScreenObservation(
            resultVisible = visual.resultVisible,
            captureAuthorized = true,
            continueControlVisible = visual.continueBandVisible,
            continueBandVisible = visual.continueBandVisible,
            continueDispatchAuthorized = dispatchAuthorized,
            capturedAtNanos = System.nanoTime(),
        )
        assertEquals(1, runController(observation))
    }

    @Test
    fun `saved defeat fixture still reaches result authority`() {
        val image = requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/result-flow/beta-v970-ranked-defeat/defeat-continue.png",
        )).use(ImageIO::read)
        val visual = assertNotNull(
            ScreenStateRecovery.fastResultVisualForFixture(image),
            ScreenStateRecovery.resultVisualEvidenceForFixture(image),
        )
        assertTrue(visual.continueBandVisible)
        assertTrue(visual.continueDispatchAuthorized)
    }

    @Test
    fun `probe telemetry logs raw band dispatch metrics and OCR separately`() {
        val line = ResultScreenProbeTelemetry.format(
            probeId = 974L,
            windowResolveMs = 0L,
            capture = ResultProbeCaptureTimings(),
            ocr = ResultProbeOcrTimings(path = "FAST_VISUAL_SINGLE_CONTINUE_ROI_AUTHORIZATION"),
            decisionMs = 0L,
            totalMs = 0L,
            resultVisible = null,
            rankProgressVisible = false,
            destinationScreen = null,
            captureAuthorized = true,
            continueControlVisible = true,
            continueBandVisible = true,
            continueDispatchAuthorized = false,
            visualMetrics = ResultScreenProbeTelemetry.formatVisualMetrics(0.040, 0.49, 0.522, 0.41),
            continueOcrText = "点去 继续\n",
        )
        assertTrue(line.contains("continueBand=true"), line)
        assertTrue(line.contains("continueDispatchAuthorized=false"), line)
        assertTrue(line.contains("centerDark=0.52200"), line)
        assertTrue(line.contains("continueOcr=点去继续"), line)
    }

    private fun runController(observation: ResultScreenObservation): Int {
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
            observe = { observation.copy(capturedAtNanos = System.nanoTime()) },
            terminalProofValid = { true },
            paused = { false },
            sameGame = { true },
            dispatchContinue = { page, _, _, _ ->
                assertEquals(TerminalResultSequenceController.Page.DEFEAT, page)
                dispatches.incrementAndGet()
                dispatched.countDown()
                TerminalResultSequenceController.DispatchOutcome(
                    attempted = true, dispatchAccepted = true,
                )
            },
            confirmDestination = { false },
            onStopped = { _, _ -> },
        )
        try {
            controller.start()
            if (observation.continueDispatchAuthorized) {
                assertTrue(dispatched.await(3, TimeUnit.SECONDS), "authorized Continue must dispatch")
            } else {
                Thread.sleep(300L)
            }
            return dispatches.get()
        } finally {
            controller.cancel("test-cleanup")
            observer.shutdownNow()
            input.shutdownNow()
        }
    }
}
