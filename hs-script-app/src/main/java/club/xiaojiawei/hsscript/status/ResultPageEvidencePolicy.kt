package club.xiaojiawei.hsscript.status

import java.util.Locale

/** Conservative text contract for identifying a terminal result screen. */
internal object ResultPageEvidencePolicy {
    private const val RESULT_CONTINUE_GRAY_LIGHT_MIN = 0.025

    data class FastVisualObservation(
        val resultVisible: Boolean?,
        val rankProgressVisible: Boolean,
        val continueControlVisible: Boolean,
        /** Raw calibrated Continue band, independent of dispatch authorization. */
        val continueBandVisible: Boolean = continueControlVisible,
        /**
         * Visual evidence alone authorizes bounded Continue dispatch. An
         * UNKNOWN result still needs the exact/fuzzy terminal ROI label, so
         * the observer must upgrade this explicitly after OCR.
         */
        val continueDispatchAuthorized: Boolean =
            continueControlVisible && (resultVisible == true || rankProgressVisible),
    )

    /**
     * Use the already-authorized frame's cheap regional measurements before
     * OCR. Full-page OCR can take 20-30 seconds; the calibrated Continue band
     * is already an input allowlist and the same result/reward signatures keep
     * rank progression distinct. A null return means no fast-path control was
     * found, so the caller should OCR to identify a post-result destination.
     */
    fun fastVisualObservation(
        continueGrayLightRatio: Double,
        bannerLowSaturationRatio: Double,
        centerDarkRatio: Double,
        bannerWarmRatio: Double,
    ): FastVisualObservation? {
        val continueVisible = continueControlVisible(continueGrayLightRatio)
        if (!continueVisible) return null
        val rankProgress = looksLikeRankProgressContinuationVisual(
            continueGrayLightRatio,
            bannerLowSaturationRatio,
            centerDarkRatio,
            bannerWarmRatio,
        )
        val result = looksLikeResultVisual(
            continueGrayLightRatio,
            bannerLowSaturationRatio,
            centerDarkRatio,
            bannerWarmRatio,
        )
        return FastVisualObservation(
            resultVisible = when {
                rankProgress || result -> true
                else -> null
            },
            rankProgressVisible = rankProgress,
            continueControlVisible = true,
            continueBandVisible = true,
            continueDispatchAuthorized = rankProgress || result,
        )
    }

    fun continueControlVisible(continueGrayLightRatio: Double): Boolean =
        continueGrayLightRatio >= RESULT_CONTINUE_GRAY_LIGHT_MIN

    /** Exact label plus the calibrated one-character live OCR variant from the v897 modal fixture. */
    fun looksLikeExactContinueControlText(ocrText: String): Boolean {
        val text = ocrText.lowercase(Locale.ROOT).replace(Regex("\\s+"), "")
        // This predicate is only consumed for a centered modal on a fresh, authorized
        // post-accepted-click frame; the caller also requires the fixed Continue ROI.
        return text.contains("点击继续") || text.contains("忌而继续") || text.contains("clicktocontinue")
    }

    /**
     * Bounded fuzzy fallback for the exact Continue ROI only.
     *
     * The v974 defeat frame garbled the fixed "点击继续" label while the
     * calibrated band stayed visible. This predicate is deliberately not a
     * generic text classifier: callers must prove they are the terminal
     * result observer and that the raw Continue band is present in the same
     * authorized frame. The normalized ROI text must be short (the real
     * label is four characters) and contain 继续 or its transposed OCR form
     * 击继; longer reward/quest text such as 奖励内容继续查看 is rejected.
     */
    fun looksLikeTerminalFuzzyContinueControlText(
        ocrText: String,
        continueBandVisible: Boolean,
        terminalObserver: Boolean,
    ): Boolean {
        if (!continueBandVisible || !terminalObserver) return false
        val text = ocrText.lowercase(Locale.ROOT)
            .replace(Regex("[\\s\\p{Punct}]+"), "")
        if (text.length !in 2..6) return false
        if (listOf("取消", "关闭", "查看", "奖励").any(text::contains)) return false
        return text.contains("继续") || text.contains("击继")
    }

    /** A bright lower-center gameplay band is not a Continue button without result or label evidence. */
    fun mayDispatchContinue(
        resultVisualVisible: Boolean?,
        rankProgressVisible: Boolean,
        exactContinueLabelVisible: Boolean,
        terminalFuzzyContinueLabelVisible: Boolean = false,
    ): Boolean = resultVisualVisible == true || rankProgressVisible ||
        exactContinueLabelVisible || terminalFuzzyContinueLabelVisible

    /**
     * A fresh terminal-authorized frame without a visible Continue control is
     * still an animation/transition candidate. Re-capture it instead of
     * running the many-ROI OCR scan on every such frame. This grants no input
     * or destination authority; destination proof is independently checked.
     */
    fun shouldWaitForFreshFrameWithoutOcr(
        firstProbe: Boolean,
        afterAcceptedClick: Boolean,
        terminalProofValid: Boolean,
        captureAuthorized: Boolean,
        continueControlVisible: Boolean,
        modalVisible: Boolean,
    ): Boolean = terminalProofValid && captureAuthorized && !continueControlVisible &&
        (!modalVisible || afterAcceptedClick)

    /**
     * During the first bounded post-terminal probes, an uncertain Continue
     * band is still a transition frame. Deferring its exact-label OCR saves
     * seconds without authorizing input: the returned observation remains
     * UNKNOWN with Continue hidden, and the later probe must still prove the
     * result visually or by the exact ROI label.
     */
    fun shouldDeferUnconfirmedFastVisualOcr(
        probeNumber: Int,
        afterAcceptedClick: Boolean,
        terminalProofValid: Boolean,
        captureAuthorized: Boolean,
        resultVisible: Boolean?,
        rankProgressVisible: Boolean,
        continueControlVisible: Boolean,
    ): Boolean = probeNumber in 1..4 && !afterAcceptedClick && terminalProofValid &&
        captureAuthorized && resultVisible == null && !rankProgressVisible && continueControlVisible
    private val outcomeTerms = listOf(
        "胜利", "胜出", "失败", "败北", "战败", "本局结果", "对战结束", "游戏结束",
        "victory", "defeat", "game over", "match over", "you win", "you lose",
    )
    private val explicitTerminalTerms = listOf(
        "本局结果", "对战结束", "游戏结束", "victory", "defeat", "game over", "match over", "you win", "you lose",
    )

    /** A fuzzy standalone “continue” OCR hit is common on live boards and is not terminal evidence. */
    fun looksLikeResultText(ocrText: String): Boolean {
        val text = ocrText.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()
        if (explicitTerminalTerms.any(text::contains)) return true
        val hasOutcome = outcomeTerms.any(text::contains)
        val hasContinue = text.contains("继续") || text.contains("continue")
        return hasOutcome && hasContinue
    }

    /**
     * Shared visual fallback for both recovery pipelines. The live loss frame
     * has a high-saturation defeat plaque. Rank progression is classified by
     * its own intermediate-screen contract below, not as a terminal result.
     */
    fun looksLikeResultVisual(
        continueGrayLightRatio: Double,
        bannerLowSaturationRatio: Double,
        centerDarkRatio: Double,
        bannerWarmRatio: Double,
    ): Boolean {
        if (continueGrayLightRatio < RESULT_CONTINUE_GRAY_LIGHT_MIN) return false
        // v4.16.915 Beta Casual win captures (2026-12-03 19:20:24,
        // 20:13:32, and 20:21:56) show distinct gold Victory plaque crops.
        // Keep each measured four-region signature tight so the extra artwork
        // does not broaden the center-dark/low-saturation contracts used by
        // rank and defeats.
        val liveCasualGoldVictoryVariant = continueGrayLightRatio in 0.038..0.042 &&
            bannerLowSaturationRatio in 0.395..0.415 &&
            centerDarkRatio in 0.345..0.378 &&
            bannerWarmRatio in 0.46..0.49
        val liveCasualGoldVictoryWideMedallionVariant = continueGrayLightRatio in 0.036..0.040 &&
            bannerLowSaturationRatio in 0.38..0.40 &&
            centerDarkRatio in 0.415..0.445 &&
            bannerWarmRatio in 0.46..0.49
        val liveCasualGoldVictoryRewardBadgeVariant = continueGrayLightRatio in 0.038..0.042 &&
            bannerLowSaturationRatio in 0.425..0.447 &&
            centerDarkRatio in 0.175..0.199 &&
            bannerWarmRatio in 0.45..0.49
        // v4.16.918's live Casual win retained the gold Victory plaque and
        // +4 badge but had a darker, wider central medal than the earlier
        // Casual captures. Keep this exact four-region cluster narrow.
        val liveCasualGoldVictoryWidePanelVariant = continueGrayLightRatio in 0.038..0.042 &&
            bannerLowSaturationRatio in 0.418..0.438 &&
            centerDarkRatio in 0.378..0.403 &&
            bannerWarmRatio in 0.445..0.475
        // v4.16.920's live Casual Victory frame (2026-12-04 08:29:30) kept
        // the same Victory +5 plaque and Continue band while its different
        // board art shifted the center/banner ratios: continue=.0413,
        // low-saturation=.3873, center-dark=.2696, warm=.4871. Keep this
        // alternate four-region cluster tight; it grants only the existing
        // same-frame result classification and visible-Continue path.
        val liveCasualGoldVictoryAlternateBoardVariant = continueGrayLightRatio in 0.038..0.042 &&
            bannerLowSaturationRatio in 0.375..0.39 &&
            centerDarkRatio in 0.255..0.285 &&
            bannerWarmRatio in 0.48..0.51
        // A second v920 frame has the same plaque over a slightly different
        // animation crop. Its independently sampled values are calibrated in
        // the paired fixture regression below.
        val liveCasualGoldVictoryAlternateAnimationVariant = continueGrayLightRatio in 0.038..0.043 &&
            bannerLowSaturationRatio in 0.40..0.43 &&
            centerDarkRatio in 0.27..0.31 &&
            bannerWarmRatio in 0.45..0.49
        // The 08:52:19 v920 recovery frame kept the Continue band and banner
        // ratios, but a different animation crop lowered center darkness to
        // .209. Treat that independently measured crop as its own narrow
        // profile so the label remains tied to the result plaque geometry.
        val liveCasualGoldVictoryAlternateAnimationCrop = continueGrayLightRatio in 0.038..0.042 &&
            bannerLowSaturationRatio in 0.405..0.415 &&
            centerDarkRatio in 0.195..0.22 &&
            bannerWarmRatio in 0.45..0.47
        // The 09:29:30 Victory +8 board has another art crop; the lower banner
        // saturation rises to .438 and central darkness to .2405. Keep its
        // independently measured four-region match constrained to this frame.
        val liveCasualGoldVictoryPlusEightVariant = continueGrayLightRatio in 0.038..0.042 &&
            bannerLowSaturationRatio in 0.432..0.445 &&
            centerDarkRatio in 0.232..0.25 &&
            bannerWarmRatio in 0.46..0.477
        // v4.16.938's 2026-12-06 Victory +2 frame kept the gold plaque and
        // lower-center Continue band, but the central artwork darkened to
        // .256 while the banner low-saturation signal rose to .410. Keep this
        // independently measured four-region cluster narrow; it authorizes
        // only the existing terminal result observer, never generic input.
        val liveCasualGoldVictoryV938Variant = continueGrayLightRatio in 0.038..0.042 &&
            bannerLowSaturationRatio in 0.40..0.42 &&
            centerDarkRatio in 0.24..0.27 &&
            bannerWarmRatio in 0.45..0.48
        // v4.16.940's first fresh Victory frame (15:48:09) rendered a nearly
        // monochrome Continue band while the result plaque remained visible.
        // The production BufferedImage replay measures continue=.04046,
        // bannerLowSaturation=.37570, centerDark=.18622, bannerWarm=.47880.
        // Keep this transition crop independently measured;
        // it only enters the terminal observer and never grants generic input.
        val liveCasualGoldVictoryV940TransitionVariant = continueGrayLightRatio in 0.039..0.042 &&
            bannerLowSaturationRatio in 0.36..0.39 &&
            centerDarkRatio in 0.17..0.20 &&
            bannerWarmRatio in 0.47..0.50
        // v4.16.955's authoritative win capture (2026-12-07 22:28:00) kept
        // the gold Victory plaque and lower-center Continue label, while the
        // banner/board crop measured continue=.03955, low-saturation=.43374,
        // center-dark=.20997, warm=.47214. Keep this measured cluster narrow;
        // it only marks the same-frame result observation. Terminal proof,
        // capture authority, and the result controller still gate input.
        val liveCasualGoldVictoryV955Variant = continueGrayLightRatio in 0.039..0.041 &&
            bannerLowSaturationRatio in 0.430..0.438 &&
            centerDarkRatio in 0.207..0.213 &&
            bannerWarmRatio in 0.469..0.476
        // v959's preserved Victory/Continue frame measured .03955/.43992/.16059/.47274.
        // Keep the four-region profile separate from the existing animation crops.
        val liveCasualGoldVictoryV959Variant = continueGrayLightRatio in 0.039..0.041 &&
            bannerLowSaturationRatio in 0.439..0.441 &&
            centerDarkRatio in 0.155..0.167 &&
            bannerWarmRatio in 0.471..0.478
        if (liveCasualGoldVictoryVariant || liveCasualGoldVictoryWideMedallionVariant ||
            liveCasualGoldVictoryRewardBadgeVariant || liveCasualGoldVictoryWidePanelVariant ||
            liveCasualGoldVictoryAlternateBoardVariant || liveCasualGoldVictoryAlternateAnimationVariant ||
            liveCasualGoldVictoryAlternateAnimationCrop || liveCasualGoldVictoryPlusEightVariant ||
            liveCasualGoldVictoryV938Variant || liveCasualGoldVictoryV940TransitionVariant ||
            liveCasualGoldVictoryV955Variant || liveCasualGoldVictoryV959Variant
        ) return true
        // The result plaque has a stable amount of warm artwork in both the
        // rank reward and live defeat captures. Menus and the pre-overlay
        // board are substantially warmer; requiring this independent regional
        // signal avoids broadening the center-dark threshold to fit a single frame.
        if (bannerWarmRatio !in 0.35..0.56) return false
        val legacyOutcomePlaqueSignature = bannerLowSaturationRatio in 0.45..0.60 && centerDarkRatio in 0.24..0.40
        if (legacyOutcomePlaqueSignature) return true

        // Deployed 574 captured a distinct defeat plaque whose centered
        // dark ratio was 0.229 (just below the original 0.24 floor). Keep this
        // alternate signature tight across all four independent regions so
        // the Gold-rank continuation page and ordinary menus remain distinct.
        val liveDefeatPlaqueVariant =
            continueGrayLightRatio in 0.025..0.060 &&
                bannerLowSaturationRatio in 0.47..0.55 &&
                centerDarkRatio in 0.21..0.239 &&
                bannerWarmRatio in 0.39..0.44
        // v4.16.576's authorized current-process capture showed the same
        // result plaque with a darker-centered panel: continue=.040,
        // low-saturation=.511, center-dark=.173, warm=.411. Keep this
        // separate, narrow signature away from the rank-progress signature.
        val lowCenterDarkDefeatPlaqueVariant =
            continueGrayLightRatio in 0.025..0.055 &&
                bannerLowSaturationRatio in 0.48..0.54 &&
                centerDarkRatio in 0.15..0.19 &&
                bannerWarmRatio in 0.39..0.44
        // v4.16.579 terminal-proof capture (1920x1080) retained the same warm
        // defeat banner and continue band, but the broad centered artwork made
        // centerDark=.429. Keep this high-dark variant tightly bounded so the
        // rank-progress panel (.19..28) and ordinary screens remain excluded.
        val highCenterDarkDefeatPlaqueVariant =
            continueGrayLightRatio in 0.035..0.045 &&
                bannerLowSaturationRatio in 0.49..0.52 &&
                centerDarkRatio in 0.41..0.45 &&
                bannerWarmRatio in 0.40..0.43
        // v4.16.902 Beta Casual victory capture (13:52:11): victory banner
        // retains the lower-center Continue control but has a cooler, less
        // muted plaque than the loss signatures. Keep this four-region win
        // cluster narrow; it is consumed only by the terminal-result observer.
        val liveVictoryPlaqueVariant = continueGrayLightRatio in 0.040..0.045 &&
            bannerLowSaturationRatio in 0.40..0.43 &&
            centerDarkRatio in 0.20..0.23 &&
            bannerWarmRatio in 0.46..0.49
        // Beta v974 stuck defeat (2026-12-18): continue=.040,
        // low-saturation~.49, center-dark=.522, warm~.41. That center-dark
        // value fell in the gap between the high-dark defeat variant
        // (.41..45) and the dark-board rank reward (.67..71), so the
        // observer treated a real defeat Continue as UNKNOWN and then
        // zeroed it when the exact ROI OCR garbled. Keep this four-region
        // cluster narrow; it only marks the terminal result observation.
        val liveDefeatPlaqueV974Variant =
            continueGrayLightRatio in 0.037..0.043 &&
                bannerLowSaturationRatio in 0.47..0.51 &&
                centerDarkRatio in 0.50..0.55 &&
                bannerWarmRatio in 0.39..0.43
        // Beta v1011 stuck defeat (2026-12-19 13:13-13:21): continue=.040,
        // low-saturation=.492-.507, center-dark=.471-.476, warm=.413-.425.
        // Center-dark fell in the gap between high-dark (.41..45) and
        // v974 (.50..55) variants; real defeat Continue looped unresolved.
        val liveDefeatPlaqueV1011Variant =
            continueGrayLightRatio in 0.037..0.043 &&
                bannerLowSaturationRatio in 0.47..0.52 &&
                centerDarkRatio in 0.45..0.50 &&
                bannerWarmRatio in 0.39..0.44
        return liveDefeatPlaqueVariant || lowCenterDarkDefeatPlaqueVariant ||
            highCenterDarkDefeatPlaqueVariant || liveVictoryPlaqueVariant ||
            liveDefeatPlaqueV974Variant || liveDefeatPlaqueV1011Variant
    }

    /**
     * Rank progression follows the first result-page Continue input. Its
     * centered medal panel is brighter than a defeat plaque but dimmer than
     * ordinary gameplay; only the calibrated banner, Continue band, and warm
     * medal signature together identify this intermediate page.
     */
    fun looksLikeRankProgressContinuationVisual(
        continueGrayLightRatio: Double,
        bannerLowSaturationRatio: Double,
        centerDarkRatio: Double,
        bannerWarmRatio: Double,
    ): Boolean {
        val capturedRankProgressSignature = continueGrayLightRatio in 0.025..0.09 &&
            bannerLowSaturationRatio in 0.07..0.16 &&
            centerDarkRatio in 0.19..0.28 &&
            bannerWarmRatio in 0.62..0.72
        val establishedRankProgressSignature = continueGrayLightRatio in 0.025..0.09 &&
            bannerLowSaturationRatio in 0.07..0.16 &&
            centerDarkRatio in 0.19..0.28 &&
            bannerWarmRatio in 0.45..0.57
        // The v4.16.577 live Gold 3 reward page after the result dismissal
        // settled at continue=.050, low-saturation=.096, center-dark=.240,
        // warm=.437. Its ribbon is blue/low-saturation while the blurred
        // board is cool, unlike the warm centered defeat-result plaque.
        val coolBoardGoldRewardSignature = continueGrayLightRatio in 0.035..0.055 &&
            bannerLowSaturationRatio in 0.085..0.14 &&
            centerDarkRatio in 0.22..0.25 &&
            bannerWarmRatio in 0.37..0.45
        // v4.16.580's live Gold 4 continuation frame had continue=.049,
        // low-saturation=.086, center-dark=.318, warm=.503. The ornate large
        // medal darkens more of the center than the earlier Gold 3 crop; keep
        // the new range specific to its continue band and muted gold ribbon.
        val largeGoldMedalRewardSignature = continueGrayLightRatio in 0.045..0.055 &&
            bannerLowSaturationRatio in 0.075..0.10 &&
            centerDarkRatio in 0.30..0.34 &&
            bannerWarmRatio in 0.48..0.53
        // The Oct 21 incident replay retained the same centered rank medal,
        // while the blurred board shifted the banner palette between captures.
        // Keep both observed clusters narrow across all four measured regions.
        val incidentCoolBoardRewardSignature = continueGrayLightRatio in 0.038..0.046 &&
            bannerLowSaturationRatio in 0.15..0.18 &&
            centerDarkRatio in 0.19..0.22 &&
            bannerWarmRatio in 0.29..0.34
        val incidentWarmBannerRewardSignature = continueGrayLightRatio in 0.037..0.044 &&
            bannerLowSaturationRatio in 0.52..0.56 &&
            centerDarkRatio in 0.25..0.29 &&
            bannerWarmRatio in 0.06..0.10
        // v4.16.695's saved rank-9 continuation frame was repeatedly
        // classified UNKNOWN despite its explicit centered badge/ribbon and
        // Continue control. Preserve its measured four-region signature
        // narrowly so it can authorize only the result-page retry path.
        val liveRankNineRewardSignature = continueGrayLightRatio in 0.040..0.050 &&
            bannerLowSaturationRatio in 0.125..0.150 &&
            centerDarkRatio in 0.190..0.215 &&
            bannerWarmRatio in 0.175..0.220
        // Oct 26 v4.16.695 rank-9 capture (08:54:02): the client rendered the
        // same centered Diamond 9 medal with a cooler, brighter blurred board.
        // Keep this incident cluster narrow so a generic board Continue label
        // cannot authorize the result-page retry path.
        val liveRankNineCoolBoardSignature = continueGrayLightRatio in 0.045..0.055 &&
            bannerLowSaturationRatio in 0.135..0.155 &&
            centerDarkRatio in 0.17..0.19 &&
            bannerWarmRatio in 0.25..0.28
        // v4.16.698 rank-10 continuation (2026-10-26 09:33): the exact
        // screenshot had a cool blurred board and warm central medal/ribbon.
        // This bounded cluster captures that changed backdrop while retaining
        // the lower-center Continue band and three independent banner signals.
        val liveRankTenCoolBoardSignature = continueGrayLightRatio in 0.043..0.052 &&
            bannerLowSaturationRatio in 0.155..0.170 &&
            centerDarkRatio in 0.170..0.190 &&
            bannerWarmRatio in 0.320..0.350
        // v4.16.765's live loss frames rendered Platinum 9 and Platinum 10
        // progress pages with the same centered medal layout but slightly
        // different board backdrops. The Continue band and all three
        // central-panel signals are still required; keep this family narrow
        // so a gameplay Continue label cannot authorize the post-result path.
        val livePlatinumProgressFamily = continueGrayLightRatio in 0.038..0.050 &&
            bannerLowSaturationRatio in 0.25..0.32 &&
            centerDarkRatio in 0.19..0.24 &&
            bannerWarmRatio in 0.30..0.40
        // 2026-11-21 Beta Platinum 9 reward capture (23:27:11) rendered the
        // same blue-ribbon rank page with a lighter/dimmer center panel than
        // the v4.16.765 family: continue=.043, low-saturation=.254,
        // center-dark=.164, warm=.394.  Keep this narrow four-region variant
        // ahead of the broad Event Quest structural detector; it only
        // authorizes the existing terminal-result path and does not grant
        // generic startup or gameplay input.
        val livePlatinumNineRewardVariant = continueGrayLightRatio in 0.038..0.050 &&
            bannerLowSaturationRatio in 0.24..0.28 &&
            centerDarkRatio in 0.15..0.18 &&
            bannerWarmRatio in 0.36..0.42
        // v4.16.791's 2026-11-22 Platinum 9 reward frame rendered a cooler,
        // brighter backdrop than the earlier rank-9 captures. It still has
        // the fixed Continue band and centered rank medal, but its measured
        // banner low-saturation ratio is ~.277 and center-dark ratio ~.154.
        // Keep this four-region signature narrow so a generic quest card
        // cannot enter the result-page path.
        val livePlatinumNineNov22RewardSignature = continueGrayLightRatio in 0.040..0.052 &&
            bannerLowSaturationRatio in 0.26..0.31 &&
            centerDarkRatio in 0.14..0.17 &&
            bannerWarmRatio in 0.25..0.30
        // v4.16.796's Platinum 10 rank-up page (2026-11-22 15:28) was
        // structurally mistaken for the broad Event Quest overlay. Its
        // centered medal is darker/larger than the prior Platinum 9 family,
        // while the fixed Continue band and muted blue ribbon remain stable.
        // Keep this four-region cluster narrow and require the same result
        // precedence as every other rank continuation; it never authorizes
        // chest dismissal or generic modal input.
        val livePlatinumTenRankUpSignature = continueGrayLightRatio in 0.040..0.055 &&
            bannerLowSaturationRatio in 0.25..0.31 &&
            centerDarkRatio in 0.32..0.38 &&
            bannerWarmRatio in 0.38..0.47
        // v4.16.799's 16:24:51 Platinum 10 continuation frame kept the
        // same centered medal but shifted its ribbon toward the cool-board
        // cluster: continue=.043, low-saturation=.271, center-dark=.318,
        // warm=.499. Keep this separate from the earlier rank-up signature
        // and require all four regions before outranking Event Quest.
        val livePlatinumTenLateRewardSignature = continueGrayLightRatio in 0.038..0.050 &&
            bannerLowSaturationRatio in 0.25..0.30 &&
            centerDarkRatio in 0.30..0.34 &&
            bannerWarmRatio in 0.47..0.53
        // v970's 18:32–18:37 ranked defeat reward retained the Continue
        // band over a dark board. The saved frames measured approximately
        // .040 / .484–.534 / .69 / .419–.454 in these four regions.
        val liveDarkBoardRankReward = continueGrayLightRatio in 0.037..0.043 &&
            bannerLowSaturationRatio in 0.48..0.54 &&
            centerDarkRatio in 0.67..0.71 &&
            bannerWarmRatio in 0.41..0.46
        return liveDarkBoardRankReward || capturedRankProgressSignature || establishedRankProgressSignature ||
            coolBoardGoldRewardSignature || largeGoldMedalRewardSignature ||
            incidentCoolBoardRewardSignature || incidentWarmBannerRewardSignature ||
            liveRankNineRewardSignature || liveRankNineCoolBoardSignature ||
            liveRankTenCoolBoardSignature || livePlatinumProgressFamily ||
            livePlatinumNineRewardVariant || livePlatinumNineNov22RewardSignature ||
            livePlatinumTenRankUpSignature || livePlatinumTenLateRewardSignature
    }

    /** The saved live trace showed GAME_OVER before its authoritative result proof arrived. */
    fun shouldStopSurrenderRetry(authoritativeTerminalState: Boolean, terminalProofAccepted: Boolean): Boolean =
        authoritativeTerminalState || terminalProofAccepted
}

/** Generic recovery may only re-enter the bounded terminal controller on a fresh, identified result control. */
internal object TerminalResultRecoveryReentryPolicy {
    fun mayReenter(
        captureAuthorized: Boolean,
        currentSessionReady: Boolean,
        trustedCurrentWindow: Boolean,
        terminalCapabilityValid: Boolean,
        paused: Boolean,
        sameGame: Boolean,
        resultVisible: Boolean?,
        continueControlVisible: Boolean,
    ): Boolean = captureAuthorized && currentSessionReady && trustedCurrentWindow &&
        terminalCapabilityValid && !paused && sameGame && resultVisible == true && continueControlVisible
}

/** Shared recovery-consumer boundary: stale or untrusted probes never reach the terminal controller. */
internal object TerminalResultRecoveryReentryConsumer {
    fun reenterIfEligible(
        captureAuthorized: Boolean,
        currentSessionReady: Boolean,
        trustedCurrentWindow: Boolean,
        terminalCapabilityValid: Boolean,
        paused: Boolean,
        sameGame: Boolean,
        observation: ResultScreenObservation,
        resumeBoundedController: (ResultScreenObservation) -> Boolean,
    ): Boolean {
        val eligible = TerminalResultRecoveryReentryPolicy.mayReenter(
            captureAuthorized = captureAuthorized && observation.captureAuthorized == true,
            currentSessionReady = currentSessionReady,
            trustedCurrentWindow = trustedCurrentWindow,
            terminalCapabilityValid = terminalCapabilityValid,
            paused = paused,
            sameGame = sameGame,
            resultVisible = observation.resultVisible,
            // Raw band alone must not re-enter the controller; the observer
            // must have authorized dispatch for this exact frame.
            continueControlVisible = observation.continueDispatchAuthorized,
        )
        return eligible && resumeBoundedController(observation)
    }
}
