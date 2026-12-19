package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.consts.CHI_SIM_DATA
import club.xiaojiawei.hsscript.consts.TESS_DATA_PATH
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import club.xiaojiawei.hsscript.strategy.mode.TournamentModeStrategy
import club.xiaojiawei.hsscriptstrategysdk.DeckStrategy
import club.xiaojiawei.hsscript.utils.SystemUtil
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.status.ScriptStatus
import club.xiaojiawei.hsscript.status.StartupInputReadiness
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Robot
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import net.sourceforge.tess4j.Tesseract

enum class ObservedTournamentMode {
    STANDARD,
    WILD,
    CASUAL,
    SWITCHING,
    UNKNOWN,
}

enum class TournamentModeConfirmationState {
    CONFIRMED,
    MISMATCH,
    SWITCHING,
    UNRECOGNIZED,
    UNSUPPORTED_TARGET,
}

data class TournamentModeObservation(
    val observedMode: ObservedTournamentMode,
    val ocrText: String,
    val evidence: String,
)

data class TournamentModeConfirmationResult(
    val state: TournamentModeConfirmationState,
    val expectedMode: RunModeEnum,
    val observedMode: ObservedTournamentMode,
    val strategyId: String?,
    val strategyName: String?,
    val deckSlot: Int?,
    val reason: String,
    val ocrText: String,
) {
    val confirmed: Boolean
        get() = state == TournamentModeConfirmationState.CONFIRMED ||
            state == TournamentModeConfirmationState.UNSUPPORTED_TARGET
}

object TournamentModeConfirmation {

    @Volatile
    private var lastOperatorAlertMode: String? = null
    private const val OCR_MAX_WIDTH = 960
    private const val STANDARD_TITLE_X = 620
    private const val STANDARD_TITLE_Y = 18
    private const val STANDARD_TITLE_WIDTH = 190
    private const val STANDARD_TITLE_HEIGHT = 50
    private const val STANDARD_TITLE_MAX_MEAN_RGB_DELTA = 1.0
    private const val WILD_TITLE_MAX_MEAN_RGB_DELTA = 1.0
    private const val CASUAL_TITLE_MAX_MEAN_RGB_DELTA = 1.0
    private const val VISUAL_MODE_MAX_MEAN_RGB_DELTA = 22.0
    private const val VISUAL_MODE_MIN_DELTA_MARGIN = 4.0
    private val standardTitleTemplate: BufferedImage? by lazy {
        runCatching {
            javaClass.getResourceAsStream("/club/xiaojiawei/hsscript/status/standard-mode-title-template.png")
                ?.use { stream -> ImageIO.read(stream) }
        }.getOrNull()
    }
    private val wildTitleTemplate: BufferedImage? by lazy {
        runCatching {
            javaClass.getResourceAsStream("/club/xiaojiawei/hsscript/status/wild-mode-title-template.png")
                ?.use { stream -> ImageIO.read(stream) }
        }.getOrNull()
    }
    private val casualTitleTemplate: BufferedImage? by lazy {
        runCatching {
            javaClass.getResourceAsStream("/club/xiaojiawei/hsscript/status/casual-mode-title-template.png")
                ?.use { stream -> ImageIO.read(stream) }
        }.getOrNull()
    }
    fun classifyModeTitle(ocrText: String): ObservedTournamentMode {
        val text = ocrText.lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), "")
            .replace("标淮", "标准")
            .replace("狂里", "狂野")

        val wild = text.contains("狂野对战") || text.contains("狂野模式")
        val standard = text.contains("标准对战") || text.contains("标准模式")
        val casual = text.contains("休闲对战") || text.contains("休闲模式")
        if (listOf(wild, standard, casual).count { it } > 1) return ObservedTournamentMode.UNKNOWN
        if (wild) return ObservedTournamentMode.WILD
        if (standard) return ObservedTournamentMode.STANDARD
        if (casual) return ObservedTournamentMode.CASUAL
        if (text.contains("选择模式") || text.contains("模式选择") || text.contains("传统对战")) {
            return ObservedTournamentMode.SWITCHING
        }
        return ObservedTournamentMode.UNKNOWN
    }

    fun evaluate(
        expectedMode: RunModeEnum,
        observation: TournamentModeObservation,
        strategyId: String?,
        strategyName: String?,
        deckSlot: Int?,
    ): TournamentModeConfirmationResult {
        val expectedObservedMode = expectedMode.toObservedMode()
            ?: return TournamentModeConfirmationResult(
                state = TournamentModeConfirmationState.UNSUPPORTED_TARGET,
                expectedMode = expectedMode,
                observedMode = observation.observedMode,
                strategyId = strategyId,
                strategyName = strategyName,
                deckSlot = deckSlot,
                reason = "unsupported-target-mode",
                ocrText = observation.ocrText,
            )

        val state =
            when (observation.observedMode) {
                expectedObservedMode -> TournamentModeConfirmationState.CONFIRMED
                ObservedTournamentMode.SWITCHING -> TournamentModeConfirmationState.SWITCHING
                ObservedTournamentMode.UNKNOWN -> TournamentModeConfirmationState.UNRECOGNIZED
                else -> TournamentModeConfirmationState.MISMATCH
            }
        return TournamentModeConfirmationResult(
            state = state,
            expectedMode = expectedMode,
            observedMode = observation.observedMode,
            strategyId = strategyId,
            strategyName = strategyName,
            deckSlot = deckSlot,
            reason = when (state) {
                TournamentModeConfirmationState.CONFIRMED -> "observed-target-mode"
                TournamentModeConfirmationState.MISMATCH -> "observed-different-mode"
                TournamentModeConfirmationState.SWITCHING -> "mode-selector-still-open"
                TournamentModeConfirmationState.UNRECOGNIZED -> "mode-title-unrecognized"
                TournamentModeConfirmationState.UNSUPPORTED_TARGET -> "unsupported-target-mode"
            },
            ocrText = observation.ocrText,
        )
    }

    fun confirmBeforeDeckSelection(
        expectedMode: RunModeEnum,
        deckStrategy: DeckStrategy,
        deckSlot: Int?,
        attempts: Int = 3,
        observer: () -> TournamentModeObservation = ::observeCurrentMode,
        sleeper: (Long) -> Unit = { millis -> Thread.sleep(millis) },
        shouldContinue: () -> Boolean = { true },
    ): Boolean {
        var lastResult: TournamentModeConfirmationResult? = null
        repeat(attempts.coerceAtLeast(1)) { attempt ->
            if (!shouldContinue()) {
                log.info {
                    "TOURNAMENT_MODE_CONFIRMATION_ABORTED reason=state-changed-before-observation " +
                        "expectedMode=${expectedMode.name} strategy=${deckStrategy.id()} deckSlot=${deckSlot ?: "n/a"}"
                }
                return false
            }
            val observation = observer()
            if (!shouldContinue()) {
                log.info {
                    "TOURNAMENT_MODE_CONFIRMATION_ABORTED reason=state-changed-during-observation " +
                        "expectedMode=${expectedMode.name} strategy=${deckStrategy.id()} deckSlot=${deckSlot ?: "n/a"}"
                }
                return false
            }
            val result = evaluate(
                expectedMode = expectedMode,
                observation = observation,
                strategyId = deckStrategy.id(),
                strategyName = deckStrategy.name(),
                deckSlot = deckSlot,
            )
            lastResult = result
            log.info {
                "TOURNAMENT_MODE_CONFIRMATION attempt=${attempt + 1} state=${result.state} " +
                    "expectedMode=${result.expectedMode.name} observedMode=${result.observedMode.name} " +
                    "strategy=${result.strategyId ?: "n/a"} strategyName=${result.strategyName ?: "n/a"} " +
                    "deckSlot=${result.deckSlot ?: "n/a"} reason=${result.reason} " +
                    "ocr=${result.ocrText.ifBlank { "<empty>" }.take(160)}"
            }
            when (result.state) {
                TournamentModeConfirmationState.CONFIRMED,
                TournamentModeConfirmationState.UNSUPPORTED_TARGET,
                -> {
                    lastOperatorAlertMode = null
                    if (result.state == TournamentModeConfirmationState.CONFIRMED &&
                        !recordConfirmedModeSelection(expectedMode)
                    ) {
                        log.warn {
                            "TOURNAMENT_MODE_START_PERMIT_NOT_RECORDED reason=exact-client-window-unverified " +
                                "expectedMode=${expectedMode.name} action=START_REQUIRES_FRESH_DECK_SCREEN_PROOF"
                        }
                    }
                    return true
                }

                TournamentModeConfirmationState.MISMATCH -> {
                    currentModeSelectionIdentity()?.let { (pid, hwnd) ->
                        StartupInputReadiness.clearSelectedTournamentMode(pid.toInt(), hwnd.toString())
                    }
                    if (shouldContinue()) reportUnsafeMode(result) else logStateChanged(result)
                    return false
                }

                TournamentModeConfirmationState.SWITCHING,
                TournamentModeConfirmationState.UNRECOGNIZED,
                -> sleeper(450)
            }
        }
        // An unknown title is not mode confirmation. Recent live evidence
        // showed the selected deck screen can be Standard while the requested
        // run mode is Wild, so a successful mode click cannot substitute for
        // fresh visible mode identity. Fail closed without taking pause
        // ownership; the user can retry after the mode is visibly correct.
        if (lastResult?.state == TournamentModeConfirmationState.UNRECOGNIZED) {
            log.warn {
                "TOURNAMENT_MODE_CONFIRMATION_FAILED action=BLOCK_DECK_SELECTION_NO_PAUSE " +
                    "expectedMode=${lastResult?.expectedMode?.name ?: "n/a"} " +
                    "strategy=${lastResult?.strategyId ?: "n/a"} deckSlot=${lastResult?.deckSlot ?: "n/a"} " +
                    "reason=${lastResult?.reason ?: "mode-title-unrecognized"} " +
                    "visibleModeRequired=true recovery=operator-confirm-mode-and-retry " +
                    "ocr=${lastResult?.ocrText?.ifBlank { "<empty>" }?.take(160) ?: "<empty>"}"
            }
            notifyOperatorOnce(
                expectedMode = lastResult?.expectedMode?.name ?: expectedMode.name,
                message = "Hearthstone's game mode could not be identified after 3 checks. " +
                    "Deck selection is blocked; select the configured mode visibly and retry. Automation was not paused.",
            )
            return false
        }
        if (shouldContinue()) reportUnsafeMode(lastResult) else logStateChanged(lastResult)
        return false
    }

    fun observeCurrentMode(): TournamentModeObservation {
        val screen = captureScreen() ?: return TournamentModeObservation(
            observedMode = ObservedTournamentMode.UNKNOWN,
            ocrText = "",
            evidence = "capture-failed",
        )
        return observeImage(screen)
    }

    /** Classify only the visible title ROI from an authorized fresh client capture. */
    internal fun observeImage(image: BufferedImage): TournamentModeObservation {
        // The checked-in title references are pixel-exact samples, while a
        // live client capture can differ slightly from scaling/antialiasing.
        // Use the nearest-template classifier when its best title is both
        // close enough and clearly separated from the opposite mode before
        // falling back to OCR. This keeps visible Wild proof usable without
        // treating a successful click or UNKNOWN OCR as mode evidence.
        val visualObservation = observeImageVisualOnly(image)
        visualObservation.takeIf { it.observedMode != ObservedTournamentMode.UNKNOWN }?.let {
            return it
        }
        log.info {
            "TOURNAMENT_MODE_VISUAL_TITLE_UNRESOLVED width=${image.width} height=${image.height} " +
                "evidence=${visualObservation.evidence} action=TRY_TITLE_OCR"
        }
        val titleText = runOCR(cropTitleRegion(image), "tournament-mode-title-frame")
        return TournamentModeObservation(
            observedMode = classifyModeTitle(titleText),
            ocrText = titleText,
            evidence = "title-roi-ocr-frame",
        )
    }

    /** Fast nearest-template mode identity for result re-entry; never falls back to OCR. */
    internal fun observeImageVisualOnly(image: BufferedImage): TournamentModeObservation {
        val wildDelta = modeTitleTemplateMeanDelta(image, wildTitleTemplate)
        val standardDelta = modeTitleTemplateMeanDelta(image, standardTitleTemplate)
        val casualDelta = modeTitleTemplateMeanDelta(image, casualTitleTemplate)
        val wildIsNearest = wildDelta != null && standardDelta != null &&
            wildDelta <= VISUAL_MODE_MAX_MEAN_RGB_DELTA &&
            listOfNotNull(standardDelta, casualDelta).all { it - wildDelta >= VISUAL_MODE_MIN_DELTA_MARGIN }
        val standardIsNearest = wildDelta != null && standardDelta != null &&
            standardDelta <= VISUAL_MODE_MAX_MEAN_RGB_DELTA &&
            listOfNotNull(wildDelta, casualDelta).all { it - standardDelta >= VISUAL_MODE_MIN_DELTA_MARGIN }
        val casualIsNearest = casualDelta != null &&
            casualDelta <= VISUAL_MODE_MAX_MEAN_RGB_DELTA &&
            listOfNotNull(wildDelta, standardDelta).all { it - casualDelta >= VISUAL_MODE_MIN_DELTA_MARGIN }
        return when {
            wildIsNearest -> TournamentModeObservation(
                ObservedTournamentMode.WILD,
                "",
                "title-visual-template-wild-nearest delta=${"%.2f".format(Locale.ROOT, wildDelta)} " +
                    "opposite=${"%.2f".format(Locale.ROOT, standardDelta)}",
            )
            standardIsNearest -> TournamentModeObservation(
                ObservedTournamentMode.STANDARD,
                "",
                "title-visual-template-standard-nearest delta=${"%.2f".format(Locale.ROOT, standardDelta)} " +
                    "opposite=${"%.2f".format(Locale.ROOT, wildDelta)}",
            )
            casualIsNearest -> TournamentModeObservation(
                ObservedTournamentMode.CASUAL,
                "",
                "title-visual-template-casual-nearest delta=${"%.2f".format(Locale.ROOT, casualDelta)} " +
                    "wild=${wildDelta?.let { "%.2f".format(Locale.ROOT, it) } ?: "missing"} " +
                    "standard=${standardDelta?.let { "%.2f".format(Locale.ROOT, it) } ?: "missing"}",
            )
            else -> TournamentModeObservation(
                ObservedTournamentMode.UNKNOWN,
                "",
                "title-visual-template-ambiguous wild=${wildDelta?.let { "%.2f".format(Locale.ROOT, it) } ?: "missing"} " +
                    "standard=${standardDelta?.let { "%.2f".format(Locale.ROOT, it) } ?: "missing"} " +
                    "casual=${casualDelta?.let { "%.2f".format(Locale.ROOT, it) } ?: "missing"}",
            )
        }
    }

    private fun modeTitleTemplateMeanDelta(image: BufferedImage, template: BufferedImage?): Double? {
        if (template == null || image.width < STANDARD_TITLE_X + STANDARD_TITLE_WIDTH ||
            image.height < STANDARD_TITLE_Y + STANDARD_TITLE_HEIGHT ||
            template.width != STANDARD_TITLE_WIDTH || template.height != STANDARD_TITLE_HEIGHT
        ) return null
        val title = image.getSubimage(STANDARD_TITLE_X, STANDARD_TITLE_Y, STANDARD_TITLE_WIDTH, STANDARD_TITLE_HEIGHT)
        var totalDelta = 0L
        val channelCount = STANDARD_TITLE_WIDTH * STANDARD_TITLE_HEIGHT * 3
        for (y in 0 until STANDARD_TITLE_HEIGHT) {
            for (x in 0 until STANDARD_TITLE_WIDTH) {
                val actual = title.getRGB(x, y)
                val expected = template.getRGB(x, y)
                totalDelta += kotlin.math.abs(((actual ushr 16) and 0xff) - ((expected ushr 16) and 0xff))
                totalDelta += kotlin.math.abs(((actual ushr 8) and 0xff) - ((expected ushr 8) and 0xff))
                totalDelta += kotlin.math.abs((actual and 0xff) - (expected and 0xff))
            }
        }
        return totalDelta.toDouble() / channelCount
    }

    /** One-sided exact-title classifier: a known Standard glyph template, otherwise UNKNOWN/OCR. */
    internal fun classifyStandardTitleVisual(image: BufferedImage): Boolean {
        val template = standardTitleTemplate ?: return false
        return matchesModeTitleTemplate(image, template, STANDARD_TITLE_MAX_MEAN_RGB_DELTA)
    }

    /** Exact title-bar template fallback prevents OCR glyph noise from misclassifying a visibly selected Wild page. */
    internal fun classifyWildTitleVisual(image: BufferedImage): Boolean {
        val template = wildTitleTemplate ?: return false
        return matchesModeTitleTemplate(image, template, WILD_TITLE_MAX_MEAN_RGB_DELTA)
    }

    /** Exact current-client title-bar fallback for Casual when OCR misreads the Chinese glyphs. */
    internal fun classifyCasualTitleVisual(image: BufferedImage): Boolean {
        val template = casualTitleTemplate ?: return false
        return matchesModeTitleTemplate(image, template, CASUAL_TITLE_MAX_MEAN_RGB_DELTA)
    }

    /** OCR only the configured mode button rectangle on a fresh selector capture. */
    internal fun hasConfiguredModeSelectorControlAtConfiguredTarget(
        image: BufferedImage,
        expectedMode: String?,
    ): Boolean = runCatching {
        val target = when (expectedMode) {
            RunModeEnum.STANDARD.name -> TournamentModeStrategy.STANDARD_MODE_RECT.getRelativeRect()
            RunModeEnum.WILD.name -> TournamentModeStrategy.WILD_MODE_RECT.getRelativeRect()
            RunModeEnum.CASUAL.name -> TournamentModeStrategy.CASUAL_MODE_RECT.getRelativeRect()
            else -> return false
        }
        val left = kotlin.math.floor(target.x).toInt().coerceIn(0, image.width - 1)
        val top = kotlin.math.floor(target.y).toInt().coerceIn(0, image.height - 1)
        val right = kotlin.math.ceil(target.x + target.width).toInt().coerceIn(left + 1, image.width)
        val bottom = kotlin.math.ceil(target.y + target.height).toInt().coerceIn(top + 1, image.height)
        val roi = image.getSubimage(left, top, right - left, bottom - top)
        val text = runOCR(roi, "tournament-mode-selector-${expectedMode?.lowercase(Locale.ROOT) ?: "unknown"}-target")
        when (expectedMode) {
            RunModeEnum.STANDARD.name -> text.contains("标准") && !text.contains("狂野") && !text.contains("休闲")
            RunModeEnum.WILD.name -> text.contains("狂野") && !text.contains("标准") && !text.contains("休闲")
            RunModeEnum.CASUAL.name -> text.contains("休闲") && !text.contains("标准") && !text.contains("狂野")
            else -> false
        }
    }.getOrElse { error ->
        log.warn(error) {
            "TOURNAMENT_MODE_SELECTOR_TARGET_OCR_FAILED expectedMode=${expectedMode ?: "UNKNOWN"} action=NO_MODE_INPUT"
        }
        false
    }

    /** Backward-compatible Wild-specific name used by existing recovery tests. */
    internal fun hasWildSelectorControlAtConfiguredTarget(image: BufferedImage): Boolean =
        hasConfiguredModeSelectorControlAtConfiguredTarget(image, RunModeEnum.WILD.name)

    private fun matchesModeTitleTemplate(
        image: BufferedImage,
        template: BufferedImage,
        maxMeanRgbDelta: Double,
    ): Boolean {
        // Clipboard/window captures may omit the final desktop row and column
        // (1919x1079); the title ROI remains at the same origin and is still
        // compared pixel-for-pixel with the known Standard template.
        if (image.width !in 1919..1920 || image.height !in 1079..1080 ||
            template.width != STANDARD_TITLE_WIDTH || template.height != STANDARD_TITLE_HEIGHT
        ) return false
        val title = image.getSubimage(STANDARD_TITLE_X, STANDARD_TITLE_Y, STANDARD_TITLE_WIDTH, STANDARD_TITLE_HEIGHT)
        var totalDelta = 0L
        val channelCount = STANDARD_TITLE_WIDTH * STANDARD_TITLE_HEIGHT * 3
        for (y in 0 until STANDARD_TITLE_HEIGHT) {
            for (x in 0 until STANDARD_TITLE_WIDTH) {
                val actual = title.getRGB(x, y)
                val expected = template.getRGB(x, y)
                totalDelta += kotlin.math.abs(((actual ushr 16) and 0xff) - ((expected ushr 16) and 0xff))
                totalDelta += kotlin.math.abs(((actual ushr 8) and 0xff) - ((expected ushr 8) and 0xff))
                totalDelta += kotlin.math.abs((actual and 0xff) - (expected and 0xff))
            }
        }
        return totalDelta.toDouble() / channelCount <= maxMeanRgbDelta
    }

    internal fun isConfirmedModeMismatch(image: BufferedImage, expectedMode: String?): Boolean {
        val observed = observeImage(image).observedMode.name
        return expectedMode in setOf(
            RunModeEnum.STANDARD.name,
            RunModeEnum.WILD.name,
            RunModeEnum.CASUAL.name,
        ) && observed in setOf(
            ObservedTournamentMode.STANDARD.name,
            ObservedTournamentMode.WILD.name,
            ObservedTournamentMode.CASUAL.name,
        ) && observed != expectedMode
    }

    private fun recordConfirmedModeSelection(expectedMode: RunModeEnum): Boolean {
        val (pid, hwnd) = currentModeSelectionIdentity() ?: return false
        if (!GameUtil.isVerifiedCurrentGameWindow(hwnd, pid)) return false
        StartupInputReadiness.recordSelectedTournamentMode(pid.toInt(), hwnd.toString(), expectedMode.name)
        return true
    }

    private fun currentModeSelectionIdentity(): Pair<Long, com.sun.jna.platform.win32.WinDef.HWND>? {
        val pid = runCatching { GameUtil.findGameProcessIdForDiagnostics() }.getOrNull() ?: return null
        val hwnd = ScriptStatus.gameHWND ?: return null
        return pid to hwnd
    }

    internal fun reportUnconfirmedDeckSelection(expectedMode: String?, observedMode: String?, reason: String) {
        val expected = expectedMode?.takeIf { it.isNotBlank() } ?: "UNKNOWN"
        log.warn {
            "TOURNAMENT_MODE_START_BLOCKED expectedMode=$expected observedMode=${observedMode ?: "UNKNOWN"} " +
                "reason=$reason action=NO_INPUT_NO_START recovery=operator-select-mode-and-retry"
        }
        notifyOperatorOnce(
            expectedMode = expected,
            message = "The configured game mode ($expected) is not visibly confirmed. Start is blocked. " +
                "Select the configured mode in Hearthstone, then retry; automation was not paused.",
        )
    }

    private fun reportUnsafeMode(result: TournamentModeConfirmationResult?) {
        if (WarEx.inWar) {
            logStateChanged(result)
            return
        }
        val evidence = UnknownStateScreenshot.capture(
            category = UnknownStateScreenshot.CATEGORY_SCREEN_RECOVERY_UNRESOLVED,
            trigger = "tournament-mode-confirmation-exhausted",
            state = "expected=${result?.expectedMode?.name ?: "UNKNOWN"}" +
                "|observed=${result?.observedMode?.name ?: "UNKNOWN"}" +
                "|strategy=${result?.strategyId ?: "UNKNOWN"}" +
                "|deckSlot=${result?.deckSlot ?: "UNKNOWN"}",
            phase = "tournament-mode-confirmation",
            label = "mode-title-confirmation-failed",
            ocrText = result?.ocrText.orEmpty(),
            visual = result?.reason.orEmpty(),
        )
        log.warn {
            "TOURNAMENT_MODE_CONFIRMATION_FAILED action=BLOCK_DECK_SELECTION_NO_PAUSE " +
                "expectedMode=${result?.expectedMode?.name ?: "n/a"} " +
                "observedMode=${result?.observedMode?.name ?: "UNKNOWN"} " +
                "strategy=${result?.strategyId ?: "n/a"} strategyName=${result?.strategyName ?: "n/a"} " +
                "deckSlot=${result?.deckSlot ?: "n/a"} reason=${result?.reason ?: "no-observation"} " +
                "ocr=${result?.ocrText?.ifBlank { "<empty>" }?.take(160) ?: "<empty>"} " +
                "boundedAttempts=true recovery=operator-confirm-mode-and-retry " +
                "screenshot=${evidence?.file?.absolutePath ?: "not-saved"}"
        }
        notifyOperatorOnce(
            expectedMode = result?.expectedMode?.name ?: "UNKNOWN",
            message = "The selected game mode does not match the configured mode. " +
                "Deck selection is blocked; select the configured mode visibly and retry. Automation was not paused.",
        )
    }

    private fun notifyOperatorOnce(expectedMode: String, message: String) {
        if (lastOperatorAlertMode == expectedMode) return
        lastOperatorAlertMode = expectedMode
        SystemUtil.notice(message)
    }

    private fun logStateChanged(result: TournamentModeConfirmationResult?) {
        log.info {
            "TOURNAMENT_MODE_CONFIRMATION_ABORTED reason=game-started-or-state-changed " +
                "expectedMode=${result?.expectedMode?.name ?: "n/a"} " +
                "observedMode=${result?.observedMode?.name ?: "UNKNOWN"} " +
                "strategy=${result?.strategyId ?: "n/a"} deckSlot=${result?.deckSlot ?: "n/a"}"
        }
    }

    private fun RunModeEnum.toObservedMode(): ObservedTournamentMode? =
        when (this) {
            RunModeEnum.STANDARD -> ObservedTournamentMode.STANDARD
            RunModeEnum.WILD -> ObservedTournamentMode.WILD
            RunModeEnum.CASUAL -> ObservedTournamentMode.CASUAL
            else -> null
        }

    private fun captureScreen(): BufferedImage? = runCatching {
        if (GraphicsEnvironment.isHeadless()) return null
        val allScreens = GraphicsEnvironment
            .getLocalGraphicsEnvironment()
            .screenDevices
            .map { it.defaultConfiguration.bounds }
            .fold(Rectangle()) { all, next -> all.union(next) }
        if (allScreens.width <= 0 || allScreens.height <= 0) return null
        val gameRect = ScriptStatus.GAME_RECT
        val candidate = if (gameRect.right - gameRect.left >= 400 && gameRect.bottom - gameRect.top >= 300) {
            Rectangle(gameRect.left, gameRect.top, gameRect.right - gameRect.left, gameRect.bottom - gameRect.top)
        } else {
            allScreens
        }
        val bounds = candidate.intersection(allScreens)
        if (bounds.width < 400 || bounds.height < 300) return null
        Robot().createScreenCapture(bounds)
    }.getOrElse { error ->
        log.warn(error) { "TOURNAMENT_MODE_CONFIRMATION_CAPTURE_FAILED" }
        null
    }

    private fun cropTitleRegion(image: BufferedImage): BufferedImage {
        // The mode title is the single line in the top centre of the deck
        // selection page (for example, 狂野对战 or 标准对战).  The previous
        // 70% x 26% crop also included the deck grid and reward panel, which
        // made Tesseract spend seconds parsing unrelated text and frequently
        // return a long, unusable string.  Keep this ROI tied to the stable
        // title geometry and leave the rest of the screen to recovery OCR.
        val x = (image.width * 0.30).toInt().coerceIn(0, image.width - 1)
        val y = 0
        val width = (image.width * 0.40).toInt().coerceAtLeast(1).coerceAtMost(image.width - x)
        val height = (image.height * 0.09).toInt().coerceAtLeast(1).coerceAtMost(image.height)
        return image.getSubimage(x, y, width, height)
    }

    private fun runOCR(
        image: BufferedImage,
        desc: String,
    ): String =
        runCatching {
            val ocrImage = resizeForOcr(image)
            // Mode confirmation is part of the normal entry path, not
            // recovery.  A PaddleX cold start can take tens of seconds and
            // would make Start/F1 feel blocked even though no game action is
            // waiting on it.  The existing local OCR is sufficient for this
            // narrow title ROI; PaddleX remains available to the bounded
            // screen-recovery and rank-diagnostic paths.
            legacyOCR(ocrImage, desc).also {
                log.info {
                    "TOURNAMENT_MODE_CONFIRMATION_OCR provider=LEGACY_FAST " +
                        "desc=$desc chars=${it.length}"
                }
            }.replace(Regex("\\s+"), "")
        }.getOrElse { error ->
            log.warn(error) { "TOURNAMENT_MODE_CONFIRMATION_OCR_FAILED desc=$desc" }
            ""
        }

    private fun legacyOCR(
        image: BufferedImage,
        desc: String,
    ): String =
        // This path is deliberately local and bounded.  TesseractEx is the
        // application's provider-aware wrapper and routes through PaddleX;
        // using it here silently turned a small title-ROI check back into a
        // slow sidecar request.  Mode confirmation is on the F1/Start
        // critical path, so use the direct legacy engine for this crop.
        Tesseract().apply {
            setDatapath(File(TESS_DATA_PATH).absolutePath)
            setLanguage(CHI_SIM_DATA)
            // The ROI is intentionally one line, so single-line segmentation
            // is both faster and less prone to borrowing glyphs from the
            // deck-selection grid.
            setPageSegMode(7)
            setVariable("user_defined_dpi", "160")
        }.doOCR(image)

    private fun resizeForOcr(image: BufferedImage): BufferedImage {
        if (image.width <= OCR_MAX_WIDTH) return image
        val scale = OCR_MAX_WIDTH.toDouble() / image.width
        val width = OCR_MAX_WIDTH
        val height = (image.height * scale).toInt().coerceAtLeast(1)
        val resized = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = resized.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_SPEED)
            graphics.drawImage(image, 0, 0, width, height, null)
        } finally {
            graphics.dispose()
        }
        return resized
    }
}
