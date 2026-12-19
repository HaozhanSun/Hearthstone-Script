package club.xiaojiawei.hsscript.status

import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResultPageEvidencePolicyTest {
    @Test
    fun `v920 exact live board-art frames stay result pages after player-name redaction`() {
        listOf(
            "/offline-ocr/result-flow/beta-v920-casual/casual-win-click-to-continue.png",
            "/offline-ocr/result-flow/beta-v920-casual/casual-win-click-to-continue-alt-board.png",
            "/offline-ocr/result-flow/beta-v920-casual/casual-win-click-to-continue-alt-animation.png",
            "/offline-ocr/result-flow/beta-v920-casual/casual-win-click-to-continue-victory-plus8.png",
        ).forEach { path ->
            val image = requireNotNull(ImageIO.read(requireNotNull(javaClass.getResourceAsStream(path))))
            val visual = requireNotNull(ScreenStateRecovery.fastResultVisualForFixture(image)) {
                ScreenStateRecovery.resultVisualEvidenceForFixture(image)
            }
            assertEquals(
                "RESULT",
                ScreenStateRecovery.classifyImageForResultFixture(image),
                "$path ${ScreenStateRecovery.resultVisualEvidenceForFixture(image)}",
            )
            assertEquals(
                "RESULT",
                UpstreamScreenStateRecovery.classifyStartupProbeImageForTest(ocrText = "", image = image),
                "generic recovery should recognize the same fresh pixels without broad OCR: $path",
            )
            assertTrue(visual.resultVisible == true, path)
            assertTrue(visual.continueControlVisible, path)
            assertFalse(visual.rankProgressVisible, path)
        }
    }

    @Test
    fun `terminal result controller reentry requires the full fresh terminal safety fence`() {
        fun eligible(
            captureAuthorized: Boolean = true,
            currentSessionReady: Boolean = true,
            trustedCurrentWindow: Boolean = true,
            terminalCapabilityValid: Boolean = true,
            paused: Boolean = false,
            sameGame: Boolean = true,
            resultVisible: Boolean? = true,
            continueControlVisible: Boolean = true,
        ) = TerminalResultRecoveryReentryPolicy.mayReenter(
            captureAuthorized, currentSessionReady, trustedCurrentWindow, terminalCapabilityValid,
            paused, sameGame, resultVisible, continueControlVisible,
        )
        assertTrue(eligible())
        assertFalse(eligible(captureAuthorized = false))
        assertFalse(eligible(currentSessionReady = false))
        assertFalse(eligible(trustedCurrentWindow = false))
        assertFalse(eligible(terminalCapabilityValid = false))
        assertFalse(eligible(paused = true))
        assertFalse(eligible(sameGame = false))
        assertFalse(eligible(resultVisible = null))
        assertFalse(eligible(continueControlVisible = false))
    }

    @Test
    fun `generic recovery consumer never forwards an unauthorized or stale observation`() {
        val stale = ResultScreenObservation(
            resultVisible = true,
            captureAuthorized = false,
            visualOnlyResultEvidence = true,
            continueControlVisible = true,
            capturedAtNanos = System.nanoTime(),
        )
        var controllerCalls = 0
        val reentered = TerminalResultRecoveryReentryConsumer.reenterIfEligible(
            captureAuthorized = true,
            currentSessionReady = true,
            trustedCurrentWindow = true,
            terminalCapabilityValid = true,
            paused = false,
            sameGame = true,
            observation = stale,
            resumeBoundedController = { controllerCalls++; true },
        )
        assertFalse(reentered)
        assertEquals(0, controllerCalls, "unauthorized pixels must not reach controller re-entry")
    }

    @Test
    fun `v918 Casual victory continue capture is recognized by the production result classifier`() {
        val image = requireNotNull(ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/result-flow/beta-v918-casual/casual-win-click-to-continue.png",
        ))))
        assertEquals(
            "RESULT",
            ScreenStateRecovery.classifyImageForResultFixture(image),
            ScreenStateRecovery.resultVisualEvidenceForFixture(image),
        )
    }

    @Test
    fun `live Beta Platinum 10 rank-up frame outranks broad Event Quest visual`() {
        val image = requireNotNull(ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/beta-live-platinum10-rank-reward-20261122-152811.png",
        ))))
        assertTrue(
            ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(
                continueGrayLightRatio = 0.049,
                bannerLowSaturationRatio = 0.262,
                centerDarkRatio = 0.360,
                bannerWarmRatio = 0.435,
            ),
            "the live Platinum 10 four-region signature must be admitted before the quest detector",
        )
        assertEquals(
            "RANK_PROGRESS_CONTINUATION",
            UpstreamScreenStateRecovery.classifyImageForResultFixture(image),
            "the exact frame must enter the bounded rank continuation path",
        )
        assertEquals(
            "RANK_PROGRESS_CONTINUATION",
            ScreenStateRecovery.classifyImageForResultFixture(image),
        )
        assertNull(
            UpstreamScreenStateRecovery.classifyFastResultOverlayForTest(image),
            "the Upstream fast-overlay consumer must not short-circuit this rank page as Event Quest",
        )
        assertNull(
            ScreenStateRecovery.classifyFastResultOverlayForTest(image),
            "the GameUtil/ScreenState result consumer must use the shared rank precedence",
        )
        val fastVisual = requireNotNull(ResultPageEvidencePolicy.fastVisualObservation(0.049, 0.262, 0.360, 0.435))
        assertTrue(fastVisual.rankProgressVisible)
        assertTrue(fastVisual.resultVisible == true)
        assertTrue(StartupQuestOverlayVisualClassifier.isQuestOverlay(image))
        assertFalse(UpstreamScreenStateRecovery.classifyImageForTest("", image) == "EVENT_QUEST_OVERLAY")
    }

    @Test
    fun `live Beta November 22 Platinum 9 reward is rank progress before quest overlay`() {
        val image = requireNotNull(ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/beta-live-platinum9-rank-reward-20261122-082555.png",
        ))))
        assertEquals(
            "RANK_PROGRESS_CONTINUATION",
            UpstreamScreenStateRecovery.classifyImageForResultFixture(image),
            "the exact live Platinum 9 reward must use the bounded result path, not Event Quest recovery; ${ScreenStateRecovery.resultVisualEvidenceForFixture(image)}",
        )
        assertFalse(
            UpstreamScreenStateRecovery.classifyImageForTest("", image) == "EVENT_QUEST_OVERLAY",
            "the same frame must never enter the generic quest-overlay branch",
        )
        assertNull(
            UpstreamScreenStateRecovery.classifyFastResultOverlayForTest(image),
            "rank progression must stay on the existing terminal-result consumer path",
        )
        assertTrue(StartupQuestOverlayVisualClassifier.isQuestOverlay(image))
    }

    @Test
    fun `live Beta sixteen twenty four rank continuation reaches both fast consumers before quest overlay`() {
        val image = requireNotNull(ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/beta-live-platinum10-rank-reward-20261122-162451.png",
        ))))
        assertEquals(
            "RANK_PROGRESS_CONTINUATION",
            UpstreamScreenStateRecovery.classifyImageForResultFixture(image),
            "the exact 16:24:51 frame must not enter the fast Event Quest path; ${ScreenStateRecovery.resultVisualEvidenceForFixture(image)}",
        )
        assertEquals("RANK_PROGRESS_CONTINUATION", ScreenStateRecovery.classifyImageForResultFixture(image))
        assertNull(UpstreamScreenStateRecovery.classifyFastResultOverlayForTest(image))
        assertNull(ScreenStateRecovery.classifyFastResultOverlayForTest(image))
        assertTrue(StartupQuestOverlayVisualClassifier.isQuestOverlay(image), "ordering regression: broad quest geometry still matches")
    }

    @Test
    fun `live Beta Platinum 9 reward fixture outranks Event Quest classifier`() {
        val image = requireNotNull(ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/beta-live-platinum9-rank-reward-20261121.png",
        ))))
        assertTrue(
            ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(
                continueGrayLightRatio = 0.043,
                bannerLowSaturationRatio = 0.254,
                centerDarkRatio = 0.164,
                bannerWarmRatio = 0.394,
            ),
            "the captured Platinum 9 Continue/ribbon/panel signature must be admitted before generic modal detection",
        )
        assertEquals(
            "RANK_PROGRESS_CONTINUATION",
            UpstreamScreenStateRecovery.classifyImageForResultFixture(image),
            "the actual live reward screenshot must not fall through to EVENT_QUEST_OVERLAY",
        )
        assertTrue(
            StartupQuestOverlayVisualClassifier.isQuestOverlay(image),
            "the regression must prove ordering: this frame still matches the broad modal geometry, but rank evidence wins first",
        )
    }

    @Test
    fun `v4 16 679 defeat screenshot signature is recognized before OCR`() {
        val observation = requireNotNull(
            ResultPageEvidencePolicy.fastVisualObservation(
                continueGrayLightRatio = 0.040,
                bannerLowSaturationRatio = 0.492,
                centerDarkRatio = 0.277,
                bannerWarmRatio = 0.402,
            ),
        )

        assertTrue(observation.resultVisible == true)
        assertTrue(observation.continueControlVisible)
        assertFalse(observation.rankProgressVisible)
    }

    @Test
    fun `generic continue OCR on gameplay is not terminal evidence`() {
        assertFalse(ResultPageEvidencePolicy.looksLikeResultText(":字XX示盾>|||||-二于7.扣击继续"))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultText("点击继续"))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultText("Continue"))
    }

    @Test
    fun `explicit result outcome with continue remains terminal evidence`() {
        assertTrue(ResultPageEvidencePolicy.looksLikeResultText("败北 点击继续"))
        assertTrue(ResultPageEvidencePolicy.looksLikeResultText("Victory - Continue"))
        assertTrue(ResultPageEvidencePolicy.looksLikeResultText("对战结束"))
    }

    @Test
    fun `authoritative terminal phase blocks surrender retries before result proof settles`() {
        assertTrue(ResultPageEvidencePolicy.shouldStopSurrenderRetry(authoritativeTerminalState = true, terminalProofAccepted = false))
        assertTrue(ResultPageEvidencePolicy.shouldStopSurrenderRetry(authoritativeTerminalState = false, terminalProofAccepted = true))
        assertFalse(ResultPageEvidencePolicy.shouldStopSurrenderRetry(authoritativeTerminalState = false, terminalProofAccepted = false))
    }

    @Test
    fun `visual-only terminal result contract excludes rank progression menus and pre-overlay frame`() {
        assertTrue(ResultPageEvidencePolicy.looksLikeResultVisual(0.040, 0.486, 0.356, 0.427))
        assertTrue(ResultPageEvidencePolicy.looksLikeResultVisual(0.040, 0.511, 0.173, 0.411))
        assertTrue(ResultPageEvidencePolicy.looksLikeResultVisual(0.0395497414, 0.4337421837, 0.2099745711, 0.4721420555))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.038, 0.4337421837, 0.2099745711, 0.4721420555))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.0395497414, 0.425, 0.2099745711, 0.4721420555))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.0395497414, 0.4337421837, 0.204, 0.4721420555))
        assertFalse(ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(
            0.0395497414, 0.4337421837, 0.2099745711, 0.4721420555,
        ))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.040, 0.511, 0.149, 0.411))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.040, 0.511, 0.191, 0.411))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.049, 0.087, 0.210, 0.497))
        assertTrue(ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(0.049, 0.087, 0.210, 0.497))
        assertTrue(ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(0.043, 0.106, 0.233, 0.522))
        assertTrue(ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(0.047, 0.090, 0.205, 0.649))
        assertFalse(ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(0.047, 0.090, 0.205, 0.76))
        assertTrue(ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(0.050, 0.096, 0.240, 0.437))
        assertFalse(ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(0.050, 0.096, 0.219, 0.437))
        assertFalse(ResultPageEvidencePolicy.looksLikeRankProgressContinuationVisual(0.050, 0.141, 0.240, 0.437))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.050, 0.096, 0.240, 0.437))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.012, 0.276, 0.259, 0.732))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.010, 0.486, 0.261, 0.427))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.040, 0.486, 0.401, 0.427))
        // Beta v1011 stuck defeat 2026-12-19: measured cluster + bounds.
        assertTrue(ResultPageEvidencePolicy.looksLikeResultVisual(0.040, 0.492, 0.473, 0.425))
        assertTrue(ResultPageEvidencePolicy.looksLikeResultVisual(0.040, 0.507, 0.471, 0.413))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.035, 0.492, 0.473, 0.425))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.040, 0.460, 0.473, 0.425))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.040, 0.492, 0.473, 0.450))
    }

    @Test
    fun `fast authorized continue observation skips OCR and preserves rank visual classification`() {
        val unknownDefeat = requireNotNull(ResultPageEvidencePolicy.fastVisualObservation(
            continueGrayLightRatio = 0.045,
            bannerLowSaturationRatio = 0.179,
            centerDarkRatio = 0.132,
            bannerWarmRatio = 0.313,
        ))
        assertTrue(unknownDefeat.continueControlVisible)
        assertTrue(unknownDefeat.resultVisible == null, "the known Continue band permits the bounded unknown-page fallback")
        assertFalse(unknownDefeat.rankProgressVisible)

        val rankProgress = requireNotNull(ResultPageEvidencePolicy.fastVisualObservation(
            continueGrayLightRatio = 0.050,
            bannerLowSaturationRatio = 0.096,
            centerDarkRatio = 0.240,
            bannerWarmRatio = 0.437,
        ))
        assertTrue(rankProgress.rankProgressVisible, "rank continuation remains distinct from defeat")
        assertTrue(rankProgress.continueControlVisible)
        assertTrue(
            ResultPageEvidencePolicy.fastVisualObservation(0.010, 0.20, 0.20, 0.20) == null,
            "a frame without the calibrated band must use the slower destination-classification path",
        )
    }

    @Test
    fun `v4 16 765 platinum nine and ten loss rank pages are recognized despite unknown OCR`() {
        listOf(
            // Platinum 10 screenshot: unknown-state-20261120-221302-677.
            doubleArrayOf(0.04183, 0.28479, 0.21924, 0.34319),
            // Platinum 9 screenshot: debug-20261120-225202-308.
            doubleArrayOf(0.04563, 0.26138, 0.20212, 0.36981),
        ).forEach { (continueBand, banner, centerDark, bannerWarm) ->
            val observation = requireNotNull(ResultPageEvidencePolicy.fastVisualObservation(
                continueGrayLightRatio = continueBand,
                bannerLowSaturationRatio = banner,
                centerDarkRatio = centerDark,
                bannerWarmRatio = bannerWarm,
            ))

            assertTrue(observation.rankProgressVisible)
            assertTrue(observation.resultVisible == true)
            assertTrue(observation.continueControlVisible)
        }
    }

    @Test
    fun `v705 gold victory metrics stay unknown but preserve the visible continue control`() {
        val fixture = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/result-flow/rc-v705-terminal-recovery/incident-evidence.txt"),
        ).bufferedReader().use { it.readLines().mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
        }.toMap() }
        val observation = requireNotNull(ResultPageEvidencePolicy.fastVisualObservation(
            continueGrayLightRatio = fixture.getValue("victory.continueGrayLightRatio").toDouble(),
            bannerLowSaturationRatio = fixture.getValue("victory.bannerLowSaturationRatio").toDouble(),
            centerDarkRatio = fixture.getValue("victory.centerDarkRatio").toDouble(),
            bannerWarmRatio = fixture.getValue("victory.bannerWarmRatio").toDouble(),
        ))
        assertNull(observation.resultVisible, "the gold Victory banner is not one of the calibrated defeat/rank signatures")
        assertFalse(observation.rankProgressVisible)
        assertTrue(observation.continueControlVisible, "fresh authorized capture still permits a bounded Continue retry")
    }
}
