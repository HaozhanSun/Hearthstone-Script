package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.strategy.mode.TournamentModeStrategy
import club.xiaojiawei.hsscript.strategy.mode.DeckSelectionInputPermit
import club.xiaojiawei.hsscript.utils.TerminalPageCleanupCoordinator
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
    fun `slow destination OCR is bypassed and deck page stays blocked until fresh Start proof`() {
        val deck = fixture("casual-deck.png")
        val resultVisual = ScreenStateRecovery.fastResultVisualForFixture(deck)
        assertEquals(null, resultVisual, "a deck destination must not carry a result Continue signature")
        val mode = TournamentModeConfirmation.observeImageVisualOnly(deck).observedMode.name
        assertEquals(RunModeEnum.CASUAL.name, mode)
        val fastDestination = ResultDeckSelectionStartProofPolicy.fastVisualEvidence(
            image = deck,
            expectedMode = RunModeEnum.CASUAL.name,
            modalVisible = false,
            continueControlVisible = false,
        )
        assertTrue(fastDestination != null, "exact mode title plus enabled Start should avoid multi-ROI OCR")
        assertEquals(ResultDeckSelectionStartProofPolicy.FAST_VISUAL_EVIDENCE, fastDestination?.evidence)
        assertFalse(ResultDeckSelectionStartProofPolicy.fastVisualEvidence(
            image = deck,
            expectedMode = RunModeEnum.WILD.name,
            modalVisible = false,
            continueControlVisible = false,
        ) != null, "a wrong configured mode must not become a destination")
        assertFalse(ResultDeckSelectionStartProofPolicy.fastVisualEvidence(
            image = deck,
            expectedMode = RunModeEnum.CASUAL.name,
            modalVisible = true,
            continueControlVisible = false,
        ) != null, "a modal-covered Start control cannot prove the destination")

        val pageDispatches = AtomicInteger()
        val startDispatches = AtomicInteger()
        val beforeProof = TournamentModeStrategy.dispatchDeckSelectionRecovery(
            freshStartProofReady = false,
            strategyId = "casual-result-fast-path",
            runMode = RunModeEnum.CASUAL,
            deckSlot = 1,
            selectDeck = { pageDispatches.incrementAndGet(); true },
            waitAfterSelection = { error("no wait before fresh proof") },
            startMatching = { startDispatches.incrementAndGet() },
        )
        assertFalse(beforeProof)
        assertEquals(0, pageDispatches.get(), "the old premature deck-page attempt must fail closed")
        assertEquals(0, startDispatches.get())

        assertTrue(ScreenStateRecovery.recordResultDeckSelectionStartProofForTest(
            image = deck,
            capturedAtNanos = System.nanoTime(),
            pid = 89_903,
            hwnd = "beta-v899-casual-result-fast-path",
            captureAuthorized = true,
            modalVisible = false,
            confidence = requireNotNull(fastDestination).confidence,
            evidence = fastDestination.evidence,
            observedModeOverride = RunModeEnum.CASUAL.name,
            expectedModeOverride = RunModeEnum.CASUAL.name,
        ))
        val afterProof = TournamentModeStrategy.dispatchDeckSelectionRecovery(
            freshStartProofReady = StartupInputReadiness.isDeckSelectionStartReady(
                89_903,
                "beta-v899-casual-result-fast-path",
                System.currentTimeMillis(),
            ),
            strategyId = "casual-result-fast-path",
            runMode = RunModeEnum.CASUAL,
            deckSlot = 1,
            selectDeck = { pageDispatches.incrementAndGet(); true },
            waitAfterSelection = {},
            startMatching = { startDispatches.incrementAndGet() },
        )
        assertTrue(afterProof)
        assertEquals(1, pageDispatches.get())
        assertEquals(1, startDispatches.get())
    }

    @Test
    fun `v920 live victory frames reenter an exhausted bounded episode and complete fresh deck proof`() {
        listOf(
            fixtureFromV920(),
            fixtureFromV920Alternate(),
            fixtureFromV920AlternateAnimation(),
            fixtureFromV920VictoryPlus8(),
        ).forEachIndexed { index, win ->
        val visual = requireNotNull(ScreenStateRecovery.fastResultVisualForFixture(win))
        assertEquals("RESULT", ScreenStateRecovery.classifyImageForResultFixture(win),
            ScreenStateRecovery.resultVisualEvidenceForFixture(win))
        assertEquals(true, visual.resultVisible)
        assertTrue(visual.continueControlVisible)
        assertFalse(visual.rankProgressVisible)

        val observer = Executors.newSingleThreadScheduledExecutor()
        val input = Executors.newSingleThreadScheduledExecutor()
        val calls = AtomicInteger()
        val continues = AtomicInteger()
        val starts = AtomicInteger()
        val destinationAccepted = AtomicBoolean(false)
        val deckProofRecorded = AtomicBoolean(false)
        val startReached = CountDownLatch(1)
        val cleanup = TerminalPageCleanupCoordinator()
        val expiredTicket = cleanup.begin().ticket!!
        repeat(TerminalPageCleanupCoordinator.DEFAULT_MAX_PROBES) {
            assertTrue(cleanup.nextProbe(expiredTicket) != null)
        }
        assertTrue(cleanup.fail(expiredTicket, "episode-deadline"))
        val failedEpisode = cleanup.begin()
        assertEquals(TerminalPageCleanupCoordinator.BeginState.FAILED, failedEpisode.state)
        val reenteredTicket = AtomicReference<TerminalPageCleanupCoordinator.Ticket?>()
        assertTrue(TerminalResultRecoveryReentryConsumer.reenterIfEligible(
            captureAuthorized = true,
            currentSessionReady = true,
            trustedCurrentWindow = true,
            terminalCapabilityValid = true,
            paused = false,
            sameGame = true,
            observation = ResultScreenObservation(
                resultVisible = visual.resultVisible,
                captureAuthorized = true,
                visualOnlyResultEvidence = true,
                continueControlVisible = visual.continueControlVisible,
                capturedAtNanos = System.nanoTime(),
            ),
            resumeBoundedController = { freshObservation ->
                reenteredTicket.set(cleanup.rearmAfterDeadline(
                    failedTicket = failedEpisode.ticket!!,
                    paused = false,
                    terminalCleanupAuthorized = true,
                    freshCaptureAuthorized = freshObservation.captureAuthorized == true,
                    resultPageVisible = freshObservation.resultVisible,
                ))
                reenteredTicket.get() != null
            },
        ), "a fresh authorized generic-recovery frame should reenter the exhausted episode")
        val resumedTicket = requireNotNull(reenteredTicket.get())
        assertEquals(1, cleanup.snapshot().failedEpisodeRearms)
        val deck = fixture("casual-deck.png")
        val pid = 89_918 + index
        val hwnd = "beta-v920-casual-win-fixture-$index"
        StartupInputReadiness.resetForTest()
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
                assertTrue(cleanup.nextProbe(resumedTicket) != null)
                if (calls.incrementAndGet() == 1) {
                    ResultScreenObservation(
                        resultVisible = visual.resultVisible,
                        captureAuthorized = true,
                        visualOnlyResultEvidence = true,
                        continueControlVisible = visual.continueControlVisible,
                        capturedAtNanos = System.nanoTime(),
                    )
                } else {
                    val observedMode = TournamentModeConfirmation.observeImageVisualOnly(deck).observedMode.name
                    val deckEvidence = requireNotNull(ResultDeckSelectionStartProofPolicy.fastVisualEvidence(
                        image = deck,
                        expectedMode = RunModeEnum.CASUAL.name,
                        modalVisible = false,
                        continueControlVisible = false,
                    ))
                    deckProofRecorded.set(StartupInputReadiness.recordStartupOnlineScreen(
                        pid = pid,
                        hwnd = hwnd,
                        screen = "DECK_SELECTION",
                        confidence = deckEvidence.confidence,
                        evidence = deckEvidence.evidence,
                        expectedRunMode = RunModeEnum.CASUAL.name,
                        observedRunMode = observedMode,
                        enabledStartButtonVisible = ScreenWatchdog.hasEnabledDeckSelectionStartButton(deck),
                        modalVisible = ScreenStateRecovery.hasCenteredModalPanel(deck),
                        foregroundVerified = true,
                    ))
                    ResultScreenObservation(
                        resultVisible = false,
                        captureAuthorized = true,
                        destinationScreen = "DECK_SELECTION",
                        destinationConfidence = deckEvidence.confidence,
                        capturedAtNanos = System.nanoTime(),
                    )
                }
            },
            terminalProofValid = { true },
            paused = { false },
            sameGame = { true },
            dispatchContinue = { _, _, _, markDispatch ->
                assertTrue(cleanup.reserveInput(resumedTicket) != null)
                markDispatch()
                continues.incrementAndGet()
                TerminalResultSequenceController.DispatchOutcome(attempted = true, dispatchAccepted = true)
            },
            confirmDestination = { observation ->
                val cleanupConfirmed = cleanup.confirmDestination(resumedTicket)
                val sameCasualDestination = observation.destinationScreen == "DECK_SELECTION" &&
                    cleanupConfirmed &&
                    deckProofRecorded.get() &&
                    StartupInputReadiness.isDeckSelectionStartReady(pid, hwnd, System.currentTimeMillis())
                destinationAccepted.set(sameCasualDestination)
                sameCasualDestination
            },
            onStopped = { reason, confirmed ->
                if (reason == "destination-confirmed" && confirmed) {
                    val accepted = TournamentModeStrategy.dispatchMatchmakingStartControlAfterFreshProof(
                        refreshProof = {
                            ScreenWatchdog.hasEnabledDeckSelectionStartButton(deck) && deckProofRecorded.get()
                        },
                        isAuthorized = {
                            StartupInputReadiness.isDeckSelectionStartReady(pid, hwnd, System.currentTimeMillis())
                        },
                        dispatchStartControl = { starts.incrementAndGet(); true },
                    )
                    if (accepted) startReached.countDown()
                }
            },
        )
        try {
            controller.start()
            assertTrue(startReached.await(9, TimeUnit.SECONDS), "snapshot=${controller.snapshot()} calls=${calls.get()} frame=$index")
            assertEquals(1, continues.get(), "the retained Victory frame should dispatch one accepted Continue")
            assertTrue(destinationAccepted.get(), "fresh same-mode Casual deck proof must confirm the destination")
            assertTrue(deckProofRecorded.get())
            assertEquals(1, starts.get(), "fresh Casual Start proof should reach the accepted Start control")
            assertEquals(TerminalPageCleanupCoordinator.State.COMPLETED, cleanup.snapshot().state)
            assertEquals(TerminalPageCleanupCoordinator.DEFAULT_MAX_PROBES + 2, cleanup.snapshot().probes)
            assertEquals(1, cleanup.snapshot().inputs)
        } finally {
            controller.cancel("test-cleanup")
            observer.shutdownNow()
            input.shutdownNow()
            StartupInputReadiness.resetForTest()
        }
        }
    }

    private fun fixtureFromV918() = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v918-casual/casual-win-click-to-continue.png"),
    ).use(ImageIO::read)

    private fun fixtureFromV920() = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v920-casual/casual-win-click-to-continue.png"),
    ).use(ImageIO::read)

    private fun fixtureFromV920Alternate() = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v920-casual/casual-win-click-to-continue-alt-board.png"),
    ).use(ImageIO::read)

    private fun fixtureFromV920AlternateAnimation() = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v920-casual/casual-win-click-to-continue-alt-animation.png"),
    ).use(ImageIO::read)

    private fun fixtureFromV920VictoryPlus8() = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v920-casual/casual-win-click-to-continue-victory-plus8.png"),
    ).use(ImageIO::read)

    @Test
    fun `v918 original board art victory remains classified after alternate board profile is added`() {
        val win = fixtureFromV918()
        val visual = requireNotNull(ScreenStateRecovery.fastResultVisualForFixture(win))
        assertEquals("RESULT", ScreenStateRecovery.classifyImageForResultFixture(win))
        assertEquals(true, visual.resultVisible)
        assertTrue(visual.continueControlVisible)
        assertFalse(visual.rankProgressVisible)
    }

    @Test
    fun `fresh same-mode result proof renews manual selector lease through accepted queue Start`() {
        val deck = fixture("casual-deck.png")
        val pid = 89_904
        val hwnd = "beta-v904-post-result-casual"
        val strategyId = "pirate-warrior-mcts"
        val requestId = "post-result-request"
        var now = System.currentTimeMillis()
        StartupInputReadiness.resetForTest()
        DeckSelectionInputPermit.invalidate()
        try {
            val evidence = requireNotNull(ResultDeckSelectionStartProofPolicy.fastVisualEvidence(
                image = deck,
                expectedMode = RunModeEnum.CASUAL.name,
                modalVisible = false,
                continueControlVisible = false,
            ))
            assertTrue(ScreenStateRecovery.recordResultDeckSelectionStartProofForTest(
                image = deck,
                capturedAtNanos = System.nanoTime(),
                pid = pid,
                hwnd = hwnd,
                captureAuthorized = true,
                modalVisible = false,
                confidence = evidence.confidence,
                evidence = evidence.evidence,
                observedModeOverride = RunModeEnum.CASUAL.name,
                expectedModeOverride = RunModeEnum.CASUAL.name,
            ))
            now = System.currentTimeMillis()
            assertTrue(StartupInputReadiness.isPostResultDeckSelectionStartReady(
                pid, hwnd, RunModeEnum.CASUAL.name, now,
            ), "the result observer's proof remains bound to this fresh, foreground-verified Casual destination")
            val postResultRecoveryProof = BetaManualTestPostResultRecoveryProofPolicy.allows(
                recoveryContextActive = true,
                terminalCleanupPending = false,
                terminalPowerLogConfirmed = true,
                exactWindowVerified = true,
                foregroundVerified = StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                    pid, hwnd, RunModeEnum.CASUAL.name, now,
                ),
                freshSameWindowModeStartProof = StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                    pid, hwnd, RunModeEnum.CASUAL.name, now,
                ),
            )
            assertTrue(postResultRecoveryProof)

            // The live recovery observer can take a second fresh frame after the result observer.
            // That exact current-window/mode/foreground proof replaces the tagged result proof;
            // it is still valid only while fresh and while current terminal Power.log evidence holds.
            now += 1
            assertTrue(StartupInputReadiness.recordStartupOnlineScreen(
                pid = pid,
                hwnd = hwnd,
                screen = "DECK_SELECTION",
                confidence = evidence.confidence,
                evidence = evidence.evidence,
                expectedRunMode = RunModeEnum.CASUAL.name,
                observedRunMode = RunModeEnum.CASUAL.name,
                enabledStartButtonVisible = true,
                modalVisible = false,
                foregroundVerified = true,
                now = now,
            ))
            assertFalse(
                StartupInputReadiness.isPostResultDeckSelectionStartReady(pid, hwnd, RunModeEnum.CASUAL.name, now),
                "a replacement capture must not reuse the stale result proof identity",
            )
            assertTrue(StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                pid, hwnd, RunModeEnum.CASUAL.name, now,
            ), "the current exact Casual Start frame independently proves the selector destination")
            val currentFreshProof = StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                pid, hwnd, RunModeEnum.CASUAL.name, now,
            )
            assertFalse(BetaManualTestPostResultRecoveryProofPolicy.allows(
                recoveryContextActive = true,
                terminalCleanupPending = false,
                terminalPowerLogConfirmed = true,
                exactWindowVerified = true,
                foregroundVerified = true,
                freshSameWindowModeStartProof = StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                    pid, hwnd, RunModeEnum.CASUAL.name,
                    now + StartupInputReadiness.DECK_SELECTION_START_PROOF_MAX_AGE_MS + 1,
                ),
            ), "an expired result destination cannot renew the manual page/slot permit")
            assertFalse(BetaManualTestPostResultRecoveryProofPolicy.allows(
                recoveryContextActive = true,
                terminalCleanupPending = false,
                terminalPowerLogConfirmed = false,
                exactWindowVerified = true,
                foregroundVerified = true,
                freshSameWindowModeStartProof = currentFreshProof,
            ), "a current session without terminal Power.log completion cannot renew the selector")
            assertFalse(BetaManualTestPostResultRecoveryProofPolicy.allows(
                recoveryContextActive = true,
                terminalCleanupPending = true,
                terminalPowerLogConfirmed = true,
                exactWindowVerified = true,
                foregroundVerified = true,
                freshSameWindowModeStartProof = currentFreshProof,
            ), "pending terminal cleanup remains a hard fence")
            assertFalse(BetaManualTestPostResultRecoveryProofPolicy.allows(
                recoveryContextActive = true,
                terminalCleanupPending = false,
                terminalPowerLogConfirmed = true,
                exactWindowVerified = true,
                foregroundVerified = false,
                freshSameWindowModeStartProof = currentFreshProof,
            ), "the current frame must belong to the foreground game window")
            val lease = BetaManualTestDeckSelectionPermit.Lease(
                requestId = requestId,
                strategyId = strategyId,
                runMode = RunModeEnum.CASUAL.name,
                expiresAtEpochMs = now + 30_000,
                startReserved = true,
            )
            val base = BetaManualTestDeckSelectionPermit.Context(
                action = BetaManualTestDeckSelectionPermit.PAGE_ACTION,
                betaChannel = true,
                permitRequestId = requestId,
                activeLease = lease,
                strategyId = strategyId,
                configuredMode = RunModeEnum.CASUAL.name,
                deckSlot = 2,
                expectedDeckSlot = 2,
                pid = pid,
                hwnd = hwnd,
                exactWindowVerified = true,
                freshForegroundSelector = currentFreshProof,
                paused = false,
                working = true,
                currentSessionReady = true,
                inWar = false,
                activeMatchmaking = false,
                terminal = true,
                rankBarrierPending = false,
                nowEpochMs = now,
                issuedAtEpochMs = now,
                postResultRecoveryProof = postResultRecoveryProof,
            )
            assertTrue(base.postResultRecoveryProof)
            val acceptedActions = mutableListOf<String>()
            BetaManualTestDeckSelectionPermit.withPermit(
                requestId, strategyId, RunModeEnum.CASUAL.name, 2, pid, hwnd, now,
            ) {
                val selection = BetaManualTestDeckSelectionPermit.dispatchPageThenSlot(
                    clickPage = { action ->
                        acceptedActions += action
                        ActionDispatchGate.allowsBetaManualTestDeckSelectionAction(base.copy(action = action))
                    },
                    clickSlot = { action ->
                        acceptedActions += action
                        ActionDispatchGate.allowsBetaManualTestDeckSelectionAction(base.copy(action = action))
                    },
                )
                assertEquals(BetaManualTestDeckSelectionPermit.ClickSequenceResult(true, true), selection)
                assertFalse(ActionDispatchGate.allowsBetaManualTestDeckSelectionAction(
                    base.copy(action = "matchmaking.start"),
                ), "the selector lease can never authorize Start")
            }
            assertEquals(
                listOf(BetaManualTestDeckSelectionPermit.PAGE_ACTION, BetaManualTestDeckSelectionPermit.SLOT_ACTION),
                acceptedActions,
                "post-result recovery must not click a mode selector",
            )
            assertTrue(DeckSelectionInputPermit.issue(strategyId, 2, pid, hwnd, true, now))
            assertTrue(DeckSelectionInputPermit.consume(strategyId, 2, pid, hwnd, now))
            assertFalse(ActionDispatchGate.allowForState(
                action = "matchmaking.start",
                paused = false,
                working = true,
                currentSessionReady = false,
                freshDeckSelectionStartReady = false,
            ), "accepted selector clicks without a fresh Start proof still cannot dispatch Start")
            assertTrue(ActionDispatchGate.allowForState(
                action = "matchmaking.start",
                paused = false,
                working = true,
                currentSessionReady = false,
                freshDeckSelectionStartReady = StartupInputReadiness.isDeckSelectionStartReady(pid, hwnd, now),
            ), "Start is independently accepted only by the fresh exact deck-page proof")
            assertFalse(StartupInputAuthorizationPolicy.allows(
                action = "matchmaking.start",
                currentSessionReady = false,
                freshOnlineMenuReady = false,
                freshDeckSelectionStartReady = false,
            ))
        } finally {
            StartupInputReadiness.resetForTest()
            DeckSelectionInputPermit.invalidate()
        }
    }

    @Test
    fun `v902 fresh win frame recognizes the visible localized Continue control`() {
        val win = javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v902-casual/casual-win-click-to-continue.png")
            ?.use(ImageIO::read) ?: error("missing exact v902 fresh win frame")
        assertTrue(ScreenStateRecovery.continueControlVisibleForFixture(win),
            ScreenStateRecovery.resultVisualEvidenceForFixture(win))
        val visual = ScreenStateRecovery.fastResultVisualForFixture(win)
        assertEquals(true, visual?.resultVisible, "measured v902 victory plaque=${ScreenStateRecovery.resultVisualEvidenceForFixture(win)}")
        val tessData = javaClass.getResource("/resources/tessdata/chi_sim.traineddata")
            ?: error("missing Chinese Tesseract model")
        val prompt = ScreenStateRecovery.readResultContinuePromptForTest(win, File(tessData.toURI()).parentFile)
        val exactContinueLabel = ResultPageEvidencePolicy.looksLikeExactContinueControlText(prompt)
        assertFalse(exactContinueLabel, "v902 Chinese glyphs are misread by the fixed-ROI OCR: $prompt")
        assertTrue(ResultPageEvidencePolicy.mayDispatchContinue(
            resultVisualVisible = visual?.resultVisible,
            rankProgressVisible = visual?.rankProgressVisible ?: false,
            exactContinueLabelVisible = exactContinueLabel,
        ), "the measured four-region victory plaque plus fresh Continue band recovers this frame despite OCR glyph errors")
    }

    @Test
    fun `v915 live Casual victory frame reaches accepted Start within ten seconds`() {
        val observer = Executors.newSingleThreadScheduledExecutor()
        val input = Executors.newSingleThreadScheduledExecutor()
        val calls = AtomicInteger()
        val continueDispatches = AtomicInteger()
        val dispatchedPages = ConcurrentLinkedQueue<TerminalResultSequenceController.Page>()
        val continueTraces = ConcurrentLinkedQueue<TerminalResultSequenceController.ContinueBoundaryTrace>()
        val acceptedStart = AtomicBoolean(false)
        val deckProofRecorded = AtomicBoolean(false)
        val continueReached = CountDownLatch(1)
        val startReached = CountDownLatch(1)
        val proofPid = 89_903
        val proofHwnd = "beta-v899-casual-result-lock-fixture"
        val deck = fixture("casual-deck.png")
        val earlierResultFrame = javaClass.getResourceAsStream(
            "/offline-ocr/result-flow/beta-v915-casual/casual-win-click-to-continue.png",
        )?.use(ImageIO::read) ?: error("missing exact earlier v4.16.915 Casual victory fixture")
        val probe8ResultFrame = javaClass.getResourceAsStream(
            "/offline-ocr/result-flow/beta-v915-casual/casual-win-click-to-continue-probe8.png",
        )?.use(ImageIO::read) ?: error("missing exact probe-8 v4.16.915 Casual victory fixture")
        val resultFrame = javaClass.getResourceAsStream(
            "/offline-ocr/result-flow/beta-v915-casual/casual-win-click-to-continue-probe9.png",
        )?.use(ImageIO::read) ?: error("missing exact probe-9 v4.16.915 Casual victory fixture")
        val earlierVisual = ScreenStateRecovery.fastResultVisualForFixture(earlierResultFrame)
        assertEquals(true, earlierVisual?.resultVisible,
            "earlier v4.16.915 victory signature=${ScreenStateRecovery.resultVisualEvidenceForFixture(earlierResultFrame)}")
        assertTrue(earlierVisual?.continueControlVisible == true)
        val probe8Visual = ScreenStateRecovery.fastResultVisualForFixture(probe8ResultFrame)
        assertEquals(true, probe8Visual?.resultVisible,
            "probe-8 v4.16.915 victory signature=${ScreenStateRecovery.resultVisualEvidenceForFixture(probe8ResultFrame)}")
        assertTrue(probe8Visual?.continueControlVisible == true)
        val probe9Visual = ScreenStateRecovery.fastResultVisualForFixture(resultFrame)
        assertEquals(true, probe9Visual?.resultVisible,
            "probe-9 v4.16.915 victory signature=${ScreenStateRecovery.resultVisualEvidenceForFixture(resultFrame)}")
        assertTrue(probe9Visual?.continueControlVisible == true)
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
                        resultVisible = true,
                        captureAuthorized = false,
                        continueControlVisible = true,
                    ) // stale/competing frame cannot authorize the exact same Continue evidence
                    2 -> {
                        val visual = ScreenStateRecovery.fastResultVisualForFixture(resultFrame)
                        assertTrue(ScreenStateRecovery.continueControlVisibleForFixture(resultFrame))
                        assertEquals(true, visual?.resultVisible,
                            "measured probe-9 v4.16.915 victory signature=${ScreenStateRecovery.resultVisualEvidenceForFixture(resultFrame)}")
                        assertTrue(visual?.continueControlVisible == true,
                            "the exact Victory observation must retain its lower-center Continue pixels")
                        assertTrue(ResultPageEvidencePolicy.mayDispatchContinue(
                            resultVisualVisible = visual?.resultVisible,
                            rankProgressVisible = visual?.rankProgressVisible ?: false,
                            exactContinueLabelVisible = false,
                        ), "fresh terminal proof plus the exact frame's calibrated Victory and Continue pixels allow bounded Continue")
                        ResultScreenObservation(
                            resultVisible = visual?.resultVisible,
                            captureAuthorized = true,
                            visualOnlyResultEvidence = visual?.resultVisible == true,
                            continueControlVisible = visual?.continueControlVisible == true,
                        )
                    }
                    else -> {
                        assertTrue(continueReached.await(1, TimeUnit.SECONDS),
                            "the captured terminal Victory page must be continued before observing its destination")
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
                continueReached.countDown()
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
            observeContinueBoundary = continueTraces::add,
        )
        try {
            controller.start()
            assertTrue(startReached.await(9, TimeUnit.SECONDS),
                "fresh Casual proof must reach accepted Start; calls=${calls.get()} continue=${continueDispatches.get()} " +
                    "snapshot=${controller.snapshot()} trace=${continueTraces.toList()}")
            assertEquals(1, continueDispatches.get(),
                "only the fresh exact result frame may Continue; calls=${calls.get()} snapshot=${controller.snapshot()}")
            assertTrue(continueTraces.any {
                it.boundary == "observer-eligibility" && !it.captureAuthorized!! && !it.actionable!! && it.scheduled == false
            }, "the stale result copy must remain blocked: ${continueTraces.toList()}")
            assertTrue(continueTraces.any {
                it.boundary == "observer-eligibility" && it.captureAuthorized!! && it.actionable!! && it.scheduled == true
            }, "the exact fresh Victory frame must be actionable and scheduled: ${continueTraces.toList()}")
            assertEquals(listOf(TerminalResultSequenceController.Page.DEFEAT), dispatchedPages.toList())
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
