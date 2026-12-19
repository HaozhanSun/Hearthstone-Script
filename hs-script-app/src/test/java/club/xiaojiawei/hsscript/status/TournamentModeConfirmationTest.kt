package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptstrategysdk.DeckStrategy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.HashSet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TournamentModeConfirmationTest {
    @Test
    fun `Casual title is distinct from Wild and ambiguous selector text is unknown`() {
        assertEquals(
            ObservedTournamentMode.CASUAL,
            TournamentModeConfirmation.classifyModeTitle("休闲对战 选择套牌"),
        )
        assertEquals(
            ObservedTournamentMode.WILD,
            TournamentModeConfirmation.classifyModeTitle("狂野对战 选择套牌"),
        )
        assertEquals(
            ObservedTournamentMode.UNKNOWN,
            TournamentModeConfirmation.classifyModeTitle("狂野对战 休闲对战"),
        )
        assertEquals(
            TournamentModeConfirmationState.MISMATCH,
            TournamentModeConfirmation.evaluate(
                expectedMode = RunModeEnum.CASUAL,
                observation = observation("狂野对战 选择套牌"),
                strategyId = PIRATE_WARRIOR,
                strategyName = "海盗战 V2.5",
                deckSlot = 2,
            ).state,
        )
    }

    @Test
    fun `configured format selector clicks do not send a cancel right click first`() {
        val source = Files.readString(moduleRoot().resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "strategy", "mode", "TournamentModeStrategy.kt",
        )))
        listOf(
            "CHANGE_MODE_RECT.lClick(isCancel = false)",
            "CLASSIC_MODE_RECT.lClick(isCancel = false)",
            "STANDARD_MODE_RECT.lClick(isCancel = false)",
            "WILD_MODE_RECT.lClick(isCancel = false)",
            "CASUAL_MODE_RECT.lClick(isCancel = false)",
        ).forEach { requiredCall ->
            assertTrue(source.contains(requiredCall), "mode selection must preserve the open selector: $requiredCall")
        }
    }

    @Test
    fun `wild target pauses before deck selection when observed title is standard`() {
        val result = TournamentModeConfirmation.evaluate(
            expectedMode = RunModeEnum.WILD,
            observation = observation("标准对战 选择套牌"),
            strategyId = PIRATE_WARRIOR,
            strategyName = "海盗战 V2.5",
            deckSlot = 2,
        )

        assertEquals(TournamentModeConfirmationState.MISMATCH, result.state)
        assertFalse(result.confirmed)
        assertEquals(ObservedTournamentMode.STANDARD, result.observedMode)
        assertEquals("observed-different-mode", result.reason)
        appendEvidence(
            "TOURNAMENT_MODE_CONFIRMATION expectedMode=WILD observedMode=${result.observedMode} " +
                "strategy=${result.strategyName} deckSlot=${result.deckSlot} action=BLOCK_DECK_SELECTION_NO_PAUSE",
        )
    }

    @Test
    fun `wild target continues when observed title is wild`() {
        val result = TournamentModeConfirmation.evaluate(
            expectedMode = RunModeEnum.WILD,
            observation = observation("选择套牌 狂野对战"),
            strategyId = PIRATE_WARRIOR,
            strategyName = "海盗战 V2.5",
            deckSlot = 2,
        )

        assertEquals(TournamentModeConfirmationState.CONFIRMED, result.state)
        assertTrue(result.confirmed)
        assertEquals(ObservedTournamentMode.WILD, result.observedMode)
    }

    @Test
    fun `mode selector still open is treated as switching not as standard or wild`() {
        val result = TournamentModeConfirmation.evaluate(
            expectedMode = RunModeEnum.WILD,
            observation = observation("选择模式 标准 狂野 休闲"),
            strategyId = PIRATE_WARRIOR,
            strategyName = "海盗战 V2.5",
            deckSlot = 2,
        )

        assertEquals(TournamentModeConfirmationState.SWITCHING, result.state)
        assertFalse(result.confirmed)
        assertEquals(ObservedTournamentMode.SWITCHING, result.observedMode)
    }

    @Test
    fun `unrecognized or conflicting text is not accepted as a correct mode`() {
        val unknown = TournamentModeConfirmation.evaluate(
            expectedMode = RunModeEnum.WILD,
            observation = observation("选择套牌 对战"),
            strategyId = PIRATE_WARRIOR,
            strategyName = "海盗战 V2.5",
            deckSlot = 2,
        )
        val conflicting = TournamentModeConfirmation.evaluate(
            expectedMode = RunModeEnum.WILD,
            observation = observation("标准对战 狂野对战"),
            strategyId = PIRATE_WARRIOR,
            strategyName = "海盗战 V2.5",
            deckSlot = 2,
        )

        assertEquals(TournamentModeConfirmationState.UNRECOGNIZED, unknown.state)
        assertEquals(ObservedTournamentMode.UNKNOWN, conflicting.observedMode)
        assertFalse(unknown.confirmed)
        assertFalse(conflicting.confirmed)
    }

    @Test
    fun `strategy default deck slot is carried into unsafe mode evidence`() {
        val choice = StrategyDefaultDeckSlotBindings.chooseDeckSlots(
            rule = null,
            strategyId = PIRATE_WARRIOR,
            globalDeckSlots = listOf(1),
            bindings = StrategyDefaultDeckSlotBindings.builtInDefaults,
        )
        val result = TournamentModeConfirmation.evaluate(
            expectedMode = RunModeEnum.WILD,
            observation = observation("标准对战"),
            strategyId = PIRATE_WARRIOR,
            strategyName = "海盗战 V2.5",
            deckSlot = choice.deckSlots.single(),
        )

        assertEquals("strategy-default-deck-slot", choice.assignmentReason)
        assertEquals(2, result.deckSlot)
        assertEquals(TournamentModeConfirmationState.MISMATCH, result.state)
    }

    @Test
    fun `tournament entry code gates deck selection behind mode confirmation`() {
        val moduleRoot = moduleRoot()
        val tournament = Files.readString(moduleRoot.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "strategy", "mode", "TournamentModeStrategy.kt",
        )))
        val confirmation = Files.readString(moduleRoot.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "status", "TournamentModeConfirmation.kt",
        )))

        assertTrue(tournament.contains("confirmBeforeDeckSelection"))
        assertTrue(tournament.indexOf("confirmBeforeDeckSelection") < tournament.indexOf("selectDeck(deckStrategy, expectedDeckSlot)"))
        assertTrue(tournament.contains("DECK_SLOT_RESOLVED"))
        assertTrue(tournament.contains("recoverDeckSelectionAndStart"))
        assertTrue(tournament.contains("GameUtil.lClickDeckSlot(deckSlot)"))
        assertFalse(tournament.contains("GameUtil.lClickDeckPos(deckSlot)"))
        assertTrue(tournament.contains("MATCHMAKING_INPUT_REQUEST mode=normal"))
        assertTrue(tournament.contains("MATCHMAKING_INPUT_RESULT accepted=\$accepted"))
        assertTrue(tournament.contains("MouseUtil.leftButtonClick("))
        assertTrue(tournament.contains("dispatchActionOverride = \"matchmaking.start\""))
        assertFalse(tournament.contains("leftButtonClickForRecovery(rect.getCenterClickPos())"))
        assertTrue(tournament.contains("MATCHMAKING_TIMEOUT_ERROR_DIALOG_CLICK_SKIPPED reason=exact-dialog-watchdog-only"))
        assertTrue(tournament.contains("scheduleMatchmakingDialogRecovery(traceId)"))
        assertTrue(confirmation.contains("title-roi-ocr"))
        assertTrue(confirmation.contains("TOURNAMENT_MODE_CONFIRMATION_OCR provider=LEGACY_FAST"))
        assertFalse(confirmation.contains("tournament-mode-fullscreen"))
        assertTrue(confirmation.contains("image.width * 0.30"))
        assertTrue(confirmation.contains("image.width * 0.40"))
        assertTrue(confirmation.contains("image.height * 0.09"))
        assertTrue(confirmation.contains("setPageSegMode(7)"))
        assertTrue(confirmation.contains("TOURNAMENT_MODE_CONFIRMATION_FAILED"))
        assertTrue(confirmation.contains("expectedMode="))
        assertTrue(confirmation.contains("observedMode="))
        assertTrue(confirmation.contains("TOURNAMENT_MODE_CONFIRMATION_ABORTED"))
    }

    @Test
    fun `slow mode observation cannot pause after gameplay starts`() {
        var inWar = false
        var observations = 0
        val result = TournamentModeConfirmation.confirmBeforeDeckSelection(
            expectedMode = RunModeEnum.WILD,
            deckStrategy = object : DeckStrategy() {
                override fun id(): String = PIRATE_WARRIOR
                override fun name(): String = "海盗战 V2.5"
                override fun deckCode(): String = ""
                override fun getRunMode(): Array<RunModeEnum> = arrayOf(RunModeEnum.WILD)
                override fun executeChangeCard(cards: HashSet<Card>) = Unit
                override fun executeOutCard() = Unit
                override fun executeDiscoverChooseCard(vararg cards: Card): Int = 0
            },
            deckSlot = 2,
            attempts = 3,
            observer = {
                observations++
                inWar = true
                observation("未知游戏画面")
            },
            sleeper = {},
            shouldContinue = { !inWar },
        )

        assertFalse(result)
        assertEquals(1, observations)
    }

    @Test
    fun `three unknown mode observations block deck selection and leave pause to the operator`() {
        var observations = 0
        try {
            PauseStatus.setAutomaticPause(false)
            val result = TournamentModeConfirmation.confirmBeforeDeckSelection(
                expectedMode = RunModeEnum.WILD,
                deckStrategy = object : DeckStrategy() {
                    override fun id(): String = PIRATE_WARRIOR
                    override fun name(): String = "海盗战 V2.5"
                    override fun deckCode(): String = ""
                    override fun getRunMode(): Array<RunModeEnum> = arrayOf(RunModeEnum.WILD)
                    override fun executeChangeCard(cards: HashSet<Card>) = Unit
                    override fun executeOutCard() = Unit
                    override fun executeDiscoverChooseCard(vararg cards: Card): Int = 0
                },
                deckSlot = 3,
                attempts = 3,
                observer = {
                    observations++
                    observation("RBEH")
                },
                sleeper = {},
                shouldContinue = { true },
            )

            assertFalse(result)
            assertEquals(3, observations)
            assertFalse(PauseStatus.isAutomaticPause)
            val source = Files.readString(moduleRoot().resolve(Path.of(
                "src", "main", "java", "club", "xiaojiawei", "hsscript", "status", "TournamentModeConfirmation.kt",
            )))
            assertFalse(source.contains("CONTINUE_DETERMINISTIC_MODE"),
                "the Sep 19 UNKNOWN fallback must not return to the startup mode path")
        } finally {
            PauseStatus.setAutomaticPause(false)
        }
    }

    @Test
    fun `live standard deck screen with unknown expected Wild mode cannot authorize matchmaking`() {
        val image = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/tournament-standard-deck-selection-20261029.png",
        )))
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(image), "saved frame contains an enabled Start control")
        val observed = TournamentModeConfirmation.observeImage(image)
        val result = TournamentModeConfirmation.evaluate(
            expectedMode = RunModeEnum.WILD,
            observation = observed,
            strategyId = "test-wild-deck",
            strategyName = "test Wild deck",
            deckSlot = 1,
        )
        assertTrue(
            result.state == TournamentModeConfirmationState.MISMATCH ||
                result.state == TournamentModeConfirmationState.UNRECOGNIZED,
            "the saved live frame must never confirm WILD; observed=${result.observedMode} ocr=${result.ocrText}",
        )
        try {
            assertFalse(StartupInputReadiness.recordDeckSelectionStart(
                pid = 25948,
                hwnd = "captured-game-window",
                confidence = 100,
                evidence = "deck-selection-title-roi",
                expectedRunMode = RunModeEnum.WILD.name,
                observedRunMode = result.observedMode.name,
                enabledStartButtonVisible = true,
                modalVisible = false,
                now = 10_000L,
            ))
            assertFalse(
                ActionDispatchGate.allowForState(
                    action = "matchmaking.start",
                    paused = false,
                    working = true,
                    currentSessionReady = false,
                    freshDeckSelectionStartReady = StartupInputReadiness.isDeckSelectionStartReady(
                        25948, "captured-game-window", 10_001L,
                    ),
                ),
                "the final action gate must block the saved Start control without target-mode proof",
            )
        } finally {
            StartupInputReadiness.resetForTest()
        }
    }

    @Test
    fun `visible Wild title template confirms mode even when title OCR is unavailable`() {
        val image = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/deck-selection-screen.png",
        )))
        val observation = TournamentModeConfirmation.observeImage(image)
        assertEquals(ObservedTournamentMode.WILD, observation.observedMode)
        assertTrue(observation.evidence.contains("wild-nearest"), observation.evidence)

        val liveWild = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/wild-deck-selection-live-20261030-030308.png",
        )))
        val liveVisualObservation = TournamentModeConfirmation.observeImageVisualOnly(liveWild)
        assertEquals(ObservedTournamentMode.WILD, liveVisualObservation.observedMode, liveVisualObservation.evidence)
        assertTrue(liveVisualObservation.evidence.contains("wild-nearest"))

        val standard = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/standard-ranked-deck-selection-user-20261029.png",
        )))
        val standardObservation = TournamentModeConfirmation.observeImage(standard)
        assertEquals(ObservedTournamentMode.STANDARD, standardObservation.observedMode)
    }

    @Test
    fun `saved live post quest deck screen confirms visible Wild and records only fresh start proof`() {
        val image = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/beta-live-wild-deck-selection-post-quest-20261108-152551.png",
        )))
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(image))

        val observation = TournamentModeConfirmation.observeImage(image)
        assertEquals(ObservedTournamentMode.WILD, observation.observedMode, observation.evidence)
        assertTrue(observation.evidence.contains("wild-nearest"))
        assertEquals(
            TournamentModeConfirmationState.CONFIRMED,
            TournamentModeConfirmation.evaluate(
                expectedMode = RunModeEnum.WILD,
                observation = observation,
                strategyId = "saved-live-wild-deck",
                strategyName = "saved live Wild deck",
                deckSlot = 1,
            ).state,
        )

        try {
            assertTrue(StartupInputReadiness.recordDeckSelectionStart(
                pid = 54740,
                hwnd = "saved-live-client-window",
                confidence = 94,
                evidence = "deck-selection-start-control-visual",
                expectedRunMode = RunModeEnum.WILD.name,
                observedRunMode = observation.observedMode.name,
                enabledStartButtonVisible = true,
                modalVisible = false,
                now = 50_000L,
            ))
            assertTrue(StartupInputReadiness.isDeckSelectionStartReady(54740, "saved-live-client-window", 50_001L))
            // The fixture proves that the post-recovery screen is the expected
            // mode and that its Start control can be authorized. It does not
            // claim that dispatching Start created a game.
        } finally {
            StartupInputReadiness.resetForTest()
        }
    }

    @Test
    fun `retained live Casual deck frame confirms title and current Elemental strategy resolves slot three`() {
        val image = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/casual-deck-selection-live-20261128-214244.png",
        )))
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(image))

        val observed = TournamentModeConfirmation.observeImage(image)
        assertEquals(ObservedTournamentMode.CASUAL, observed.observedMode, observed.toString())
        assertTrue(observed.evidence.contains("casual-nearest"), observed.evidence)

        val currentElemental = BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID
        val choice = StrategyDefaultDeckSlotBindings.chooseDeckSlots(
            rule = null,
            strategyId = currentElemental,
            globalDeckSlots = listOf(9),
            bindings = StrategyDefaultDeckSlotBindings.builtInDefaults,
        )
        assertEquals(listOf(3), choice.deckSlots)
        assertEquals("strategy-default-deck-slot", choice.assignmentReason)

        val tournament = Files.readString(moduleRoot().resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "strategy", "mode", "TournamentModeStrategy.kt",
        )))
        assertTrue(tournament.contains("GameUtil.lClickDeckSlot(deckSlot)"))
        assertTrue(tournament.indexOf("confirmBeforeDeckSelection") < tournament.indexOf("selectDeck(deckStrategy, expectedDeckSlot)"))
    }

    @Test
    fun `mode title classifier leaves an equally near synthetic title unknown`() {
        val resourceBase = "/club/xiaojiawei/hsscript/status/"
        val wild = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "${resourceBase}wild-mode-title-template.png",
        )))
        val standard = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "${resourceBase}standard-mode-title-template.png",
        )))
        val ambiguous = java.awt.image.BufferedImage(1920, 1080, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (y in 0 until wild.height) {
            for (x in 0 until wild.width) {
                val wildPixel = wild.getRGB(x, y)
                val standardPixel = standard.getRGB(x, y)
                val red = (((wildPixel ushr 16) and 0xff) + ((standardPixel ushr 16) and 0xff)) / 2
                val green = (((wildPixel ushr 8) and 0xff) + ((standardPixel ushr 8) and 0xff)) / 2
                val blue = ((wildPixel and 0xff) + (standardPixel and 0xff)) / 2
                ambiguous.setRGB(620 + x, 18 + y, (red shl 16) or (green shl 8) or blue)
            }
        }

        val observation = TournamentModeConfirmation.observeImageVisualOnly(ambiguous)
        assertEquals(ObservedTournamentMode.UNKNOWN, observation.observedMode)
        assertTrue(observation.evidence.contains("ambiguous"), observation.evidence)
    }

    @Test
    fun `latest live Standard deck frame cannot authorize Wild and startMatching preflights readiness`() {
        val image = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/standard-deck-selection-live-20261029-040056.png",
        )))
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(image))
        val observation = TournamentModeConfirmation.observeImage(image)
        val result = TournamentModeConfirmation.evaluate(
            expectedMode = RunModeEnum.WILD,
            observation = observation,
            strategyId = "test-wild-deck",
            strategyName = "test Wild deck",
            deckSlot = 1,
        )
        assertTrue(
            result.state == TournamentModeConfirmationState.MISMATCH ||
                result.state == TournamentModeConfirmationState.UNRECOGNIZED,
            "the live Standard screenshot may be read as Standard or unknown, but never as confirmed Wild: ${result.observedMode}",
        )
        assertFalse(StartupInputReadiness.recordDeckSelectionStart(
            pid = 25948,
            hwnd = "captured-game-window",
            confidence = 100,
            evidence = "deck-selection-title-roi",
            expectedRunMode = RunModeEnum.WILD.name,
            observedRunMode = result.observedMode.name,
            enabledStartButtonVisible = true,
            modalVisible = false,
            now = 30_000L,
        ))
        assertFalse(StartupInputReadiness.isDeckSelectionStartReady(25948, "captured-game-window", 30_001L))

        val root = moduleRoot()
        val source = Files.readString(root.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "strategy", "mode", "TournamentModeStrategy.kt",
        )))
        val startMatching = source.substring(source.indexOf("fun startMatching()"))
        assertTrue(startMatching.indexOf("isStartupScreenConfirmedForAction(\"matchmaking.start\")") >= 0)
        assertTrue(startMatching.indexOf("isStartupScreenConfirmedForAction(\"matchmaking.start\")") <
            startMatching.indexOf("clickMatchmakingControl(START_RECT)"),
            "readiness rejection must stop before Start and automatic deck completion inputs")
        StartupInputReadiness.resetForTest()
    }

    @Test
    fun `wrong mode deck frame authorizes neither selector click nor Start without mode-selector proof`() {
        val image = javax.imageio.ImageIO.read(requireNotNull(javaClass.getResourceAsStream(
            "/offline-ocr/screen-recovery/tournament-wild-deck-standard-mode-20261029.png",
        )))
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(image))
        val observed = TournamentModeConfirmation.observeImage(image)
        assertEquals(ObservedTournamentMode.STANDARD, observed.observedMode)
        assertTrue(observed.evidence.contains("standard-nearest"), observed.evidence)

        try {
            assertFalse(StartupInputReadiness.recordDeckSelectionStart(
                pid = 27692,
                hwnd = "captured-game-window",
                confidence = 100,
                evidence = "deck-selection-title-roi",
                expectedRunMode = RunModeEnum.WILD.name,
                observedRunMode = observed.observedMode.name,
                enabledStartButtonVisible = true,
                modalVisible = false,
                now = 20_000L,
            ))
            val freshDeckProof = StartupInputReadiness.isDeckSelectionStartReady(
                27692,
                "captured-game-window",
                20_001L,
            )
            listOf("mode.open-selector", "mode.select-wild", "matchmaking.start").forEach { action ->
                assertFalse(
                    ActionDispatchGate.allowForState(
                        action = action,
                        paused = false,
                        working = true,
                        currentSessionReady = false,
                        freshDeckSelectionStartReady = freshDeckProof,
                    ),
                    "unknown/mismatched mode evidence must not authorize $action",
                )
            }
        } finally {
            StartupInputReadiness.resetForTest()
        }
    }

    private fun observation(text: String): TournamentModeObservation =
        TournamentModeObservation(
            observedMode = TournamentModeConfirmation.classifyModeTitle(text),
            ocrText = text,
            evidence = "offline-test",
        )

    private fun moduleRoot(): Path =
        listOf(Path.of("."), Path.of("hs-script-app"))
            .first { Files.isRegularFile(it.resolve(Path.of("src", "main", "java", "club", "xiaojiawei", "hsscript", "status", "TournamentModeConfirmation.kt"))) }

    private fun appendEvidence(text: String) {
        val evidence = Path.of("target", "offline-evidence", "tournament-mode-confirmation.log")
        Files.createDirectories(evidence.parent)
        Files.writeString(evidence, text.trimEnd() + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    companion object {
        private const val PIRATE_WARRIOR = DEFAULT_PIRATE_WARRIOR_STRATEGY_ID
    }
}
