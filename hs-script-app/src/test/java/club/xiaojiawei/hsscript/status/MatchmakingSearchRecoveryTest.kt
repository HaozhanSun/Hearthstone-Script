package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.listener.log.PowerLogListener
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.starter.StartupScreenProbeRetryPolicy
import club.xiaojiawei.hsscript.utils.RobotInputDispatchBoundary
import club.xiaojiawei.hsscript.status.surrender.CurrentGameSurrenderTerminalEvidence
import club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
import club.xiaojiawei.hsscript.status.surrender.MulliganRankDispatchBarrier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import club.xiaojiawei.hsscript.strategy.mode.MatchmakingDialogRecoveryPolicy
import club.xiaojiawei.hsscript.strategy.mode.MatchmakingInputGuardPolicy
import club.xiaojiawei.hsscript.strategy.mode.TournamentModeStrategy
import javax.imageio.ImageIO

class MatchmakingSearchRecoveryTest {
    @Test
    fun `rejected start dispatch records no matchmaking intent but accepted start still does`() {
        LifecycleTrace.resetMatchmakingEvidenceForTest()
        try {
            LifecycleTrace.markMatchmakingInputDispatched(now = 100_000L, dispatchAccepted = false)
            assertFalse(LifecycleTrace.hasRecentMatchmakingInputIntent(now = 100_001L))
            assertFalse(LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(now = 100_001L))
            assertFalse(
                ScreenRecoveryCapturePurposePolicy.purposeForStateRecovery(
                    tournamentMode = true,
                    activeGame = false,
                    mulligan = false,
                    terminal = false,
                    recentInputIntent = LifecycleTrace.hasRecentMatchmakingInputIntent(now = 100_001L),
                ) == ScreenRecoveryCapturePurpose.MATCHMAKING_SEARCH,
                "rejected input cannot grant matchmaking capture authority or defer stale-screen recovery",
            )

            LifecycleTrace.markMatchmakingInputDispatched(now = 101_000L, dispatchAccepted = true)
            assertTrue(LifecycleTrace.hasRecentMatchmakingInputIntent(now = 101_001L))
            assertTrue(LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(now = 101_001L))
        } finally {
            LifecycleTrace.resetMatchmakingEvidenceForTest()
        }
    }

    @Test
    fun `fresh confirmed search screen reconciles queue intent after final start proof expires`() {
        LifecycleTrace.resetMatchmakingEvidenceForTest()
        try {
            val rejectedAt = 100_000L
            LifecycleTrace.markMatchmakingInputDispatched(dispatchAccepted = false, now = rejectedAt)
            assertFalse(LifecycleTrace.hasRecentMatchmakingInputIntent(rejectedAt + 1))

            val confirmedAt = rejectedAt + 30_000L
            val visibleSearch = ScreenStateRecovery.StartGameErrorDialogProbe(
                state = MatchmakingDialogRecoveryPolicy.Probe.NO_ERROR_DIALOG,
                provider = "VISUAL_SIGNATURE",
                reason = "matchmaking-search-screen-visible",
            )
            assertFalse(MatchmakingQueueLifecycleEvidencePolicy.propagateIfAuthoritative(
                probe = visibleSearch,
                captureAuthorized = false,
                powerLogLength = 106_649L,
                observedAt = confirmedAt,
            ), "the ScreenStateRecovery probe callsite must require authorized current capture")
            assertFalse(LifecycleTrace.hasRecentMatchmakingInputIntent(confirmedAt + 1))
            assertTrue(MatchmakingQueueLifecycleEvidencePolicy.propagateIfAuthoritative(
                probe = visibleSearch,
                captureAuthorized = true,
                powerLogLength = 106_649L,
                observedAt = confirmedAt,
            ), "fresh authorized search-screen evidence is authoritative even after the final click gate rejects")
            assertTrue(LifecycleTrace.hasRecentActiveMatchmakingScreen(confirmedAt + 1))
            assertTrue(LifecycleTrace.hasRecentMatchmakingInputIntent(confirmedAt + 1),
                "a confirmed UI transition must establish queue intent without pretending the click succeeded")

            val unknown = visibleSearch.copy(provider = "LEGACY", reason = "ocr-unknown")
            assertFalse(MatchmakingQueueLifecycleEvidencePolicy.propagateIfAuthoritative(
                probe = unknown,
                captureAuthorized = false,
                powerLogLength = 106_649L,
                observedAt = confirmedAt + 1,
            ), "unverified screen probes cannot establish queue intent")
        } finally {
            LifecycleTrace.resetMatchmakingEvidenceForTest()
        }
    }

    @Test
    fun `fresh authorized search evidence is reconciled at both recovery callsites`() {
        val source = listOf(
            java.io.File("src/main/java/club/xiaojiawei/hsscript/status/UpstreamScreenStateRecovery.kt"),
            java.io.File("hs-script-app/src/main/java/club/xiaojiawei/hsscript/status/UpstreamScreenStateRecovery.kt"),
        ).first(java.io.File::isFile).readText()
        val screenStateSource = listOf(
            java.io.File("src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt"),
            java.io.File("hs-script-app/src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt"),
        ).first(java.io.File::isFile).readText()
        assertTrue(
            source.contains("MatchmakingQueueLifecycleEvidencePolicy.propagateClassifiedSearchScreenIfAuthorized"),
            "the Upstream ScreenKind.MATCHMAKING callsite must use the authorized lifecycle adapter",
        )
        assertTrue(
            source.substringAfter("MatchmakingQueueLifecycleEvidencePolicy.propagateClassifiedSearchScreenIfAuthorized")
                .take(220).contains("captureAuthorized = true"),
            "the Upstream MATCHMAKING adapter is reached only after foreground authority is revalidated",
        )
        assertTrue(
            screenStateSource.contains("captureAuthorized = captureResult.foregroundConfirmed"),
            "the ScreenStateRecovery probe must pass its fresh foreground-authority result",
        )
        assertTrue(
            screenStateSource.contains("MatchmakingQueueLifecycleEvidencePolicy.propagateIfAuthoritative("),
            "the ScreenStateRecovery error-dialog policy callsite must use the lifecycle authority adapter",
        )
        assertTrue(
            screenStateSource.substringAfter("MatchmakingQueueLifecycleEvidencePolicy.propagateIfAuthoritative(")
                .take(420)
                .contains("captureAuthorized = captureResult.foregroundConfirmed"),
            "ScreenStateRecovery must not reconcile queue intent from an unverified probe",
        )
        val tournamentSource = listOf(
            java.io.File("src/main/java/club/xiaojiawei/hsscript/strategy/mode/TournamentModeStrategy.kt"),
            java.io.File("hs-script-app/src/main/java/club/xiaojiawei/hsscript/strategy/mode/TournamentModeStrategy.kt"),
        ).first(java.io.File::isFile).readText()
        assertTrue(
            tournamentSource.contains("ScreenStateRecovery.refreshFreshDeckSelectionStartProofForMatchmaking()"),
            "final Start must refresh an exact deck-screen proof after the completion sequence",
        )
        assertTrue(
            tournamentSource.contains("dispatchMatchmakingStartControlAfterFreshProof("),
            "both initial and post-completion Start clicks must use the fresh-proof consumer seam",
        )
        assertTrue(
            screenStateSource.contains("MATCHMAKING_START_PROOF_REFRESH decision="),
            "the fresh-proof callsite must emit a structured decision reason",
        )
        assertTrue(
            screenStateSource.contains("TournamentModeConfirmation.observeImageVisualOnly"),
            "the final Start refresh must remain bounded and avoid a second expensive OCR probe",
        )
        assertTrue(
            screenStateSource.contains("purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE"),
            "the final Start refresh must use the bounded pre-session startup-capture exception",
        )
        assertTrue(
            screenStateSource.contains("captureLockWaitMillis = MATCHMAKING_START_PROOF_CAPTURE_LOCK_WAIT_MS"),
            "the final Start refresh must use the bounded focus-lock retry rather than failing on a transient capture-null",
        )
        assertNull(
            ScreenRecoveryCapturePurposePolicy.preflightRejectionReason(
                currentSessionReady = false,
                preSessionQueueModalAuthorized = false,
                preSessionMatchmakingAuthorized = false,
                preSessionStartupClientProbeAuthorized = ScreenRecoveryCapturePurposePolicy
                    .allowsPreSessionStartupClientProbe(
                        ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                        currentSessionReady = false,
                    ),
            ),
            "an exact startup proof may classify a pre-session deck screen before CREATE_GAME",
        )
        assertFalse(
            ScreenRecoveryCapturePurposePolicy.allowsPreSessionStaleClientProbe(
                purpose = ScreenRecoveryCapturePurpose.STALE_CLIENT_PROBE,
                nonGameplayScreen = true,
                activeGame = false,
                mulligan = false,
                terminal = false,
                stuckForMs = 0L,
                warModelAuthoritative = false,
            ),
            "the stale-client purpose must not be weakened to authorize an immediate Start refresh",
        )

        LifecycleTrace.resetMatchmakingEvidenceForTest()
        try {
            val observedAt = 210_000L
            val searchProbe = ScreenStateRecovery.StartGameErrorDialogProbe(
                state = MatchmakingDialogRecoveryPolicy.Probe.NO_ERROR_DIALOG,
                provider = "VISUAL_SIGNATURE",
                reason = "matchmaking-search-screen-visible",
            )
            assertFalse(
                MatchmakingQueueLifecycleEvidencePolicy.propagateIfAuthoritative(
                    probe = searchProbe,
                    captureAuthorized = false,
                    powerLogLength = 0L,
                    observedAt = observedAt,
                ),
                "ScreenStateRecovery must reject an untrusted queue frame",
            )
            assertTrue(
                MatchmakingQueueLifecycleEvidencePolicy.propagateIfAuthoritative(
                    probe = searchProbe,
                    captureAuthorized = true,
                    powerLogLength = 0L,
                    observedAt = observedAt,
                ),
                "ScreenStateRecovery must accept a fresh authorized visual queue frame even with an empty Power.log",
            )
            assertTrue(LifecycleTrace.hasRecentActiveMatchmakingScreen(observedAt + 1))
            assertTrue(LifecycleTrace.hasRecentMatchmakingInputIntent(observedAt + 1))

            LifecycleTrace.resetMatchmakingEvidenceForTest()
            val classified = UpstreamScreenStateRecovery.classifyImageForTest("", syntheticSearchScreen())
            assertEquals("MATCHMAKING", classified)
            assertFalse(
                MatchmakingQueueLifecycleEvidencePolicy.propagateClassifiedSearchScreenIfAuthorized(
                    screenKind = classified ?: "UNKNOWN",
                    captureAuthorized = false,
                    observedAt = observedAt + 1_000L,
                ),
                "Upstream MATCHMAKING must reject a stale/unverified capture",
            )
            assertTrue(
                MatchmakingQueueLifecycleEvidencePolicy.propagateClassifiedSearchScreenIfAuthorized(
                    screenKind = classified ?: "UNKNOWN",
                    captureAuthorized = true,
                    observedAt = observedAt + 1_000L,
                ),
                "Upstream MATCHMAKING must reconcile only a fresh authorized classified screen",
            )
            assertTrue(LifecycleTrace.hasRecentActiveMatchmakingScreen(observedAt + 1_001L))
            assertTrue(LifecycleTrace.hasRecentMatchmakingInputIntent(observedAt + 1_001L))
        } finally {
            LifecycleTrace.resetMatchmakingEvidenceForTest()
        }
    }

    @Test
    fun `create game and terminal completion clear stale queue evidence but fresh queue remains authoritative`() {
        LifecycleTrace.resetMatchmakingEvidenceForTest()
        PowerLogListener.resetTerminalInputFenceForTest()
        try {
            LifecycleTrace.markActiveMatchmakingScreenObserved(now = 1_000L)
            assertTrue(LifecycleTrace.hasRecentMatchmakingInputIntent(now = 1_001L))
            PowerLogListener.observeCurrentGameTerminalEvidenceLine("D 01:00:00.000 CREATE_GAME")
            assertFalse(LifecycleTrace.hasRecentMatchmakingInputIntent(now = 1_001L))

            LifecycleTrace.markMatchmakingInputDispatched(dispatchAccepted = true, now = 2_000L)
            PowerLogListener.markCurrentGameResultHandled()
            assertFalse(LifecycleTrace.hasRecentMatchmakingInputIntent(now = 2_001L))

            LifecycleTrace.markActiveMatchmakingScreenObserved(now = 3_000L)
            PowerLogListener.markCurrentGameResultHandled()
            assertTrue(LifecycleTrace.hasRecentActiveMatchmakingScreen(now = 3_001L))
        } finally {
            LifecycleTrace.resetMatchmakingEvidenceForTest()
            PowerLogListener.resetTerminalInputFenceForTest()
        }
    }

    @Test
    fun `mode changing recovery guard is limited to one minute after matchmaking dispatch`() {
        LifecycleTrace.clearActiveMatchmakingScreenObserved("entry-guard-test-reset")
        try {
            LifecycleTrace.markMatchmakingInputDispatched(dispatchAccepted = true, now = 100_000L)
            assertTrue(LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(now = 159_999L))
            assertFalse(LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(now = 160_000L))
            assertFalse(LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(now = 99_999L))
        } finally {
            LifecycleTrace.clearActiveMatchmakingScreenObserved("entry-guard-test-cleanup")
        }
    }

    @Test
    fun `game17 fresh queue screenshot supersedes unconfirmed result probe and stale FILL_DECK state`() {
        val wasWorking = WorkTimeListener.working
        val wasPaused = PauseStatus.isPause
        LifecycleTrace.resetMatchmakingEvidenceForTest()
        MandatoryRankSurrenderGuard.resetForTest()
        MulliganRankDispatchBarrier.resetForTest()
        try {
            WorkTimeListener.working = true
            PauseStatus.setManualPause(false)
            val terminalCapability = beginTerminalCleanup()
            assertFalse(ActionDispatchGate.allow("matchmaking.start"))

            // Game17's result probe saw TOURNAMENT but could not confirm the
            // destination. The delayed watchdog still carried this terminal
            // fingerprint after the UI had already moved into active search.
            val searchScreen = syntheticSearchScreen()
            assertEquals(
                "MATCHMAKING",
                UpstreamScreenStateRecovery.classifyImageForTest("了了/人三三|于AS二是/", searchScreen),
            )
            assertEquals(
                "matchmaking-search-visual",
                UpstreamScreenStateRecovery.classificationEvidenceForImageTest("", searchScreen),
            )
            val freshQueueTransition = ScreenStateRecovery.recoveryTransitionForTest("搜寻对手 取消")
            assertEquals("MATCHMAKING", freshQueueTransition?.screen)
            assertEquals("WAIT_FOR_GAMEPLAY", freshQueueTransition?.action)
            assertFalse(freshQueueTransition?.enterStrategy ?: true)
            assertFalse(MatchmakingQueueLifecycleEvidencePolicy.propagateClassifiedSearchScreenIfAuthorized(
                screenKind = "MATCHMAKING",
                captureAuthorized = false,
                observedAt = 199_999L,
            ), "an unverified upstream frame must not establish queue intent")
            assertFalse(MatchmakingQueueLifecycleEvidencePolicy.propagateClassifiedSearchScreenIfAuthorized(
                screenKind = "UNKNOWN",
                captureAuthorized = true,
                observedAt = 199_999L,
            ), "a different classified screen must not establish queue intent")
            assertFalse(LifecycleTrace.hasRecentMatchmakingInputIntent(200_000L))

            assertTrue(
                UpstreamScreenStateRecovery.confirmPendingTerminalCleanupAtMatchmaking(
                    screenKind = "MATCHMAKING",
                    confidence = 98,
                    freshCaptureAuthorized = true,
                    resultPageEvidenceVisible = false,
                ),
            )
            assertTrue(MatchmakingQueueLifecycleEvidencePolicy.propagateClassifiedSearchScreenIfAuthorized(
                screenKind = "MATCHMAKING",
                captureAuthorized = true,
                observedAt = 200_000L,
            ), "the Upstream recovery MATCHMAKING callsite must reconcile only the classified authorized search screen")
            assertTrue(LifecycleTrace.hasRecentActiveMatchmakingScreen(200_001L))
            assertTrue(LifecycleTrace.hasRecentMatchmakingInputIntent(200_001L))
            assertFalse(MandatoryRankSurrenderGuard.isTerminalCleanupPending())
            assertFalse(MandatoryRankSurrenderGuard.isTerminalCleanupCapabilityValid(terminalCapability))
            assertFalse(ActionDispatchGate.allowForState(
                action = "matchmaking.start",
                paused = false,
                working = true,
                currentSessionReady = true,
            ), "terminal cleanup release is separate from the required fresh configured-mode Start proof")
            assertEquals(MulliganRankDispatchBarrier.State.IDLE, MulliganRankDispatchBarrier.currentState())
        } finally {
            LifecycleTrace.resetMatchmakingEvidenceForTest()
            MandatoryRankSurrenderGuard.resetForTest()
            MulliganRankDispatchBarrier.resetForTest()
            WorkTimeListener.working = wasWorking
            PauseStatus.setManualPause(wasPaused)
        }
    }

    @Test
    fun `unknown popup evidence stays unresolved and cannot clear result cleanup`() {
        val wasWorking = WorkTimeListener.working
        val wasPaused = PauseStatus.isPause
        MandatoryRankSurrenderGuard.resetForTest()
        MulliganRankDispatchBarrier.resetForTest()
        try {
            WorkTimeListener.working = true
            PauseStatus.setManualPause(false)
            beginTerminalCleanup()

            val unknownPopup = BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB).apply {
                createGraphics().also { graphics ->
                    graphics.color = Color(65, 65, 65)
                    graphics.fillRect(0, 0, width, height)
                    graphics.dispose()
                }
            }
            assertNull(UpstreamScreenStateRecovery.classifyImageForTest("完全无法识别", unknownPopup))
            assertFalse(
                UpstreamScreenStateRecovery.confirmPendingTerminalCleanupAtMatchmaking(
                    screenKind = "UNKNOWN",
                    confidence = 0,
                    freshCaptureAuthorized = false,
                    resultPageEvidenceVisible = false,
                ),
            )
            assertTrue(MandatoryRankSurrenderGuard.isTerminalCleanupPending())
            // Unknown screens must not schedule a matchmaking action attempt;
            // keeping the cleanup barrier is safe and produces no gate spam.
        } finally {
            MandatoryRankSurrenderGuard.resetForTest()
            MulliganRankDispatchBarrier.resetForTest()
            WorkTimeListener.working = wasWorking
            PauseStatus.setManualPause(wasPaused)
        }
    }

    @Test
    fun `matchmaking classification cannot clear terminal cleanup while result Continue is visible`() {
        val wasWorking = WorkTimeListener.working
        val wasPaused = PauseStatus.isPause
        MandatoryRankSurrenderGuard.resetForTest()
        try {
            WorkTimeListener.working = true
            PauseStatus.setManualPause(false)
            val capability = beginTerminalCleanup()

            assertFalse(
                UpstreamScreenStateRecovery.confirmPendingTerminalCleanupAtMatchmaking(
                    screenKind = "MATCHMAKING",
                    confidence = 98,
                    freshCaptureAuthorized = true,
                    resultPageEvidenceVisible = true,
                ),
                "contradictory visible result/Continue evidence must override generic queue classification",
            )
            assertTrue(MandatoryRankSurrenderGuard.isTerminalCleanupPending())
            assertTrue(MandatoryRankSurrenderGuard.isTerminalCleanupCapabilityValid(capability))

            assertTrue(
                MandatoryRankSurrenderGuard.confirmAtFreshDeckSelection(
                    screenKind = "DECK_SELECTION",
                    confidence = 98,
                    visualEvidence = "deck-selection-title",
                    freshObservation = true,
                ),
                "a clean, fresh deck destination remains able to complete terminal cleanup",
            )
            assertFalse(MandatoryRankSurrenderGuard.isTerminalCleanupPending())
        } finally {
            MandatoryRankSurrenderGuard.resetForTest()
            WorkTimeListener.working = wasWorking
            PauseStatus.setManualPause(wasPaused)
        }
    }

    @Test
    fun `search visual bypasses slow and unreliable error-modal OCR`() {
        val probe = ScreenStateRecovery.probeStartGameErrorDialogForImage(
            syntheticSearchScreen(),
            "offline-search-fixture",
        ) { _, _ -> error("a visually identified active queue must not invoke OCR") }
        assertEquals(MatchmakingDialogRecoveryPolicy.Probe.NO_ERROR_DIALOG, probe.state)
        assertEquals("VISUAL_SIGNATURE", probe.provider)
        assertEquals("matchmaking-search-screen-visible", probe.reason)
    }

    @Test
    fun `visual search fixture blocks duplicate queue input with empty Power log`() {
        val probe = ScreenStateRecovery.probeStartGameErrorDialogForImage(
            syntheticSearchScreen(),
            "offline-search-queue-input-guard",
        ) { _, _ -> error("visual search must not invoke OCR") }
        assertEquals(MatchmakingDialogRecoveryPolicy.Probe.NO_ERROR_DIALOG, probe.state)
        assertEquals(
            MatchmakingInputGuardPolicy.Decision.BLOCK_ACTIVE_SEARCH,
            MatchmakingInputGuardPolicy.decide(
                observedScreen = "MATCHMAKING",
                recentActiveSearchEvidence = false,
            ),
        )
    }

    @Test
    fun `post-start guard blocks uncertain capture before any deck completion retry`() {
        assertEquals(
            MatchmakingInputGuardPolicy.Decision.BLOCK_UNCERTAIN_AFTER_START,
            TournamentModeStrategy.postStartMatchmakingInputDecisionForTest(
                observedScreen = null,
                recentActiveSearchEvidence = false,
            ),
            "an accepted Start followed by a capture/focus gap must not authorize completion or final-Start clicks",
        )
        assertEquals(
            MatchmakingInputGuardPolicy.Decision.BLOCK_ACTIVE_SEARCH,
            TournamentModeStrategy.postStartMatchmakingInputDecisionForTest(
                observedScreen = null,
                recentActiveSearchEvidence = true,
            ),
            "a recent search latch remains the stronger queue veto",
        )
        assertEquals(
            MatchmakingInputGuardPolicy.Decision.BLOCK_ACTIVE_SEARCH,
            TournamentModeStrategy.postStartMatchmakingInputDecisionForTest(
                observedScreen = "MATCHMAKING",
                recentActiveSearchEvidence = false,
            ),
        )
    }

    @Test
    fun `queue start establishes bounded pre-session capture authority`() {
        assertTrue(
            ScreenRecoveryCapturePurposePolicy.allowsPreSessionMatchmaking(
                purpose = ScreenRecoveryCapturePurpose.MATCHMAKING_SEARCH,
                tournamentMode = true,
                activeGame = false,
                mulligan = false,
                terminal = false,
                recentInputIntent = true,
            ),
        )
    }

    @Test
    fun `upstream stale recovery uses matchmaking purpose before current session log exists`() {
        assertEquals(
            ScreenRecoveryCapturePurpose.MATCHMAKING_SEARCH,
            ScreenRecoveryCapturePurposePolicy.purposeForStateRecovery(
                tournamentMode = true,
                activeGame = false,
                mulligan = false,
                terminal = false,
                recentInputIntent = true,
            ),
        )

        val transition = ScreenStateRecovery.recoveryTransitionForImageForTest(
            image = syntheticSearchScreen(),
            ocrText = "",
            targeted = emptyMap(),
        )
        assertEquals("MATCHMAKING", transition?.screen)
        assertEquals("WAIT_FOR_GAMEPLAY", transition?.action)
        assertFalse(
            ScreenRecoveryCapturePurposePolicy.purposeForStateRecovery(
                tournamentMode = true,
                activeGame = false,
                mulligan = false,
                terminal = false,
                recentInputIntent = false,
            ) == ScreenRecoveryCapturePurpose.MATCHMAKING_SEARCH,
            "without a queue intent, stale recovery must not gain pre-session authority",
        )
    }

    @Test
    fun `search signature rejects deck error and reconnect dialogs`() {
        listOf(
            "deck-selection-screen.png",
            "start-game-error-dialog-over-deck-selection.png",
            "reconnect-failure-dialog-over-deck-selection.png",
        ).forEach { name ->
            val path = "/offline-ocr/screen-recovery/$name"
            val image = requireNotNull(javaClass.getResourceAsStream(path)) { "missing fixture $path" }
                .use(ImageIO::read)
            assertFalse(MatchmakingSearchVisualPolicy.isVisible(image), "false search classification for $name")
        }
    }

    @Test
    fun `fresh start error modal outranks deck underlay and accepts only one confirm before transition`() {
        val modal = loadFixture("start-game-error-dialog-over-deck-selection.png")
        val exactErrorText = "发生错误 开始游戏时发生了错误。请等待几分钟然后再试。确定"

        assertTrue(ScreenStateRecovery.hasCenteredModalPanel(modal))
        assertEquals(
            "START_GAME_ERROR_DIALOG",
            UpstreamScreenStateRecovery.classifyImageForTest(exactErrorText, modal),
        )
        assertEquals(
            "start-game-error-dialog-exact-ocr-and-modal",
            UpstreamScreenStateRecovery.classificationEvidenceForImageTest(exactErrorText, modal),
            "the fresh modal evidence must outrank the deck-selection title behind it",
        )
        assertNull(
            UpstreamScreenStateRecovery.classifyImageForTest("选择套牌 狂野对战", modal),
            "a centered modal without its exact error contract must not authorize the deck underlay",
        )

        val deck = loadFixture("deck-selection-screen.png")
        assertEquals(
            "DECK_SELECTION",
            UpstreamScreenStateRecovery.classifyImageForTest("选择套牌 狂野对战 开始", deck),
            "a fresh post-dismissal deck frame is the observable transition target",
        )

        val gate = StartupErrorDialogDismissalGate()
        val first = gate.tryBegin(50204L, "native@0x1605ca")
        assertTrue(first.allowed)
        var dispatched = 0
        assertTrue(gate.resolve(50204L, "native@0x1605ca", inputAccepted = true))
        dispatched++
        val second = gate.tryBegin(50204L, "native@0x1605ca")
        assertFalse(second.allowed, "an accepted Confirm must not be sent again while the modal persists")
        assertEquals(1, dispatched)
        assertEquals(
            "confirm-already-accepted-awaiting-transition",
            second.reason,
            "the recovery log contract must direct the caller to a fresh non-modal reprobe",
        )
        assertEquals(
            MatchmakingDialogRecoveryPolicy.Action.CONFIRMED_DISMISSED,
            MatchmakingDialogRecoveryPolicy.decide(
                MatchmakingDialogRecoveryPolicy.Context(false, true, false),
                MatchmakingDialogRecoveryPolicy.Probe.NO_ERROR_DIALOG,
                completedAttempts = 1,
                priorClickSent = true,
            ).action,
        )
        val unknown = MatchmakingDialogRecoveryPolicy.decide(
            MatchmakingDialogRecoveryPolicy.Context(false, true, false),
            MatchmakingDialogRecoveryPolicy.Probe.UNKNOWN,
            completedAttempts = 0,
            priorClickSent = false,
        )
        assertEquals(MatchmakingDialogRecoveryPolicy.Action.WAIT_AND_RETRY, unknown.action)
        assertEquals(null, MatchmakingDialogRecoveryPolicy.dispatchConfirm(unknown) { dispatched++ ; true })
        gate.reset()
        assertTrue(gate.tryBegin(50204L, "native@0x1605ca").allowed, "a fresh incident may re-arm after reset")
    }

    @Test
    fun `saved Battle net launcher capture cannot classify as queue or grant startup menu proof`() {
        val path = "/offline-ocr/screen-recovery/battlenet-launcher-home-20261029-035301.png"
        val image = requireNotNull(javaClass.getResourceAsStream(path)) { "missing fixture $path" }
            .use(ImageIO::read)
        assertTrue(BattleNetLauncherVisualPolicy.isVisible(image))
        assertFalse(MatchmakingSearchVisualPolicy.isVisible(image))
        assertNull(UpstreamScreenStateRecovery.classifyImageForTest("搜寻对手 取消", image))
        assertNull(ScreenStateRecovery.recoveryTransitionForImageForTest(image, "搜寻对手 取消", emptyMap()))
        assertFalse(
            StartupInputReadiness.recordStartupOnlineScreen(
                pid = 7188,
                hwnd = "native@0x1605ca",
                screen = "MATCHMAKING",
                confidence = 98,
                evidence = "matchmaking-search-visual",
                enabledStartButtonVisible = false,
                modalVisible = false,
                now = 100L,
            ),
            "queue visuals must not mint generic startup online-menu readiness",
        )
        assertFalse(StartupInputReadiness.isMenuReady(7188, "native@0x1605ca", "TOURNAMENT"))
    }

    @Test
    fun `startup handoff defers on captured Battle net frame then classifies fresh hub chooser without OCR`() {
        val launcherPath = "/offline-ocr/screen-recovery/battlenet-launcher-startup-live-20261031-redacted.png"
        val launcher = requireNotNull(javaClass.getResourceAsStream(launcherPath)) { "missing fixture $launcherPath" }
            .use(ImageIO::read)
        val chooserPath = "/offline-ocr/screen-recovery/hub-mode-chooser-live-20261029-035630.png"
        val chooser = requireNotNull(javaClass.getResourceAsStream(chooserPath)) { "missing fixture $chooserPath" }
            .use(ImageIO::read)

        StartupInputReadiness.resetForTest()
        try {
            assertEquals(
                StartupHandoffProgressPolicy.PreOcrAction.DEFER_BATTLENET_LAUNCHER,
                StartupHandoffProgressPolicy.preOcrAction(
                    purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                    currentSessionReady = false,
                    battleNetLauncherVisual = BattleNetLauncherVisualPolicy.isVisible(launcher),
                    hubModeChooserVisual = HubModeChooserVisualPolicy.isVisible(launcher),
                    modalVisible = false,
                ),
            )
            assertFalse(StartupInputReadiness.isMenuReady(7188, "native@0x1605ca", "TOURNAMENT"),
                "a launcher handoff frame defers; it grants no startup readiness")
            assertFalse(StartupInputReadiness.isHubTraditionalBattleSelectionReady(
                7188, "native@0x1605ca", "HUB",
            ), "a launcher frame grants no chooser action")
            assertEquals(
                StartupHandoffProgressPolicy.PreOcrAction.RUN_OCR,
                StartupHandoffProgressPolicy.preOcrAction(
                    purpose = ScreenRecoveryCapturePurpose.STALE_CLIENT_PROBE,
                    currentSessionReady = false,
                    battleNetLauncherVisual = true,
                    hubModeChooserVisual = false,
                    modalVisible = false,
                ),
                "launcher fast-defer is restricted to the startup handoff purpose",
            )

            assertEquals(
                StartupHandoffProgressPolicy.PreOcrAction.CLASSIFY_HUB_CHOOSER_VISUALLY,
                StartupHandoffProgressPolicy.preOcrAction(
                    purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                    currentSessionReady = false,
                    battleNetLauncherVisual = BattleNetLauncherVisualPolicy.isVisible(chooser),
                    hubModeChooserVisual = HubModeChooserVisualPolicy.isVisible(chooser),
                    modalVisible = false,
                ),
            )
            assertEquals("TOURNAMENT", UpstreamScreenStateRecovery.classifyImageForTest("", chooser),
                "the fresh four-button chooser is classified visually without waiting on broad OCR")
            assertTrue(StartupHubModeChooserPolicy.canAuthorizeTraditionalBattleSelection(
                purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                currentSessionReady = false,
                screenKind = "TOURNAMENT",
                confidence = 94,
                evidence = "hub-mode-chooser-visual",
                currentMode = "HUB",
                modalVisible = false,
                activeGame = false,
                activeMatchmaking = false,
                trustedCurrentWindow = true,
            ), "fresh chooser evidence permits only its exact Traditional Battle entry action")
            assertFalse(StartupInputReadiness.isMenuReady(7188, "native@0x1605ca", "TOURNAMENT"))
            StartupInputReadiness.recordHubModeChooser(7188, "native@0x1605ca", now = 2_000L)
            assertTrue(StartupInputReadiness.isHubTraditionalBattleSelectionReady(
                7188, "native@0x1605ca", "HUB", now = 2_001L,
            ), "only the later fresh chooser frame creates its narrow one-use entry proof")
            assertFalse(StartupInputReadiness.isMenuReady(7188, "native@0x1605ca", "TOURNAMENT"),
                "a chooser action proof never becomes generic online-menu readiness")
            assertFalse(StartupInputReadiness.isDeckSelectionStartReady(7188, "native@0x1605ca", now = 2_001L),
                "chooser proof cannot authorize matchmaking Start")
        } finally {
            StartupInputReadiness.resetForTest()
        }
    }

    @Test
    fun `saved Hearthstone hub chooser keeps its narrow configured mode entry proof`() {
        val path = "/offline-ocr/screen-recovery/hub-mode-chooser-live-20261029-035630.png"
        val image = requireNotNull(javaClass.getResourceAsStream(path)) { "missing fixture $path" }
            .use(ImageIO::read)
        assertFalse(BattleNetLauncherVisualPolicy.isVisible(image))
        assertEquals("TOURNAMENT", UpstreamScreenStateRecovery.classifyImageForTest("", image))
        assertTrue(StartupHubModeChooserPolicy.shouldDeferGenericIdleUnblock(
            screenKind = "TOURNAMENT", screenMode = "HUB", hubModeChooserVisual = true,
        ), "the exact chooser has a specific authorized entry action; generic top-left clicks must defer")
        assertFalse(StartupHubModeChooserPolicy.shouldDeferGenericIdleUnblock(
            screenKind = "TOURNAMENT", screenMode = "TOURNAMENT", hubModeChooserVisual = true,
        ), "a tournament screen does not inherit the HUB chooser exception")
        StartupInputReadiness.resetForTest()
        try {
            StartupInputReadiness.recordHubModeChooser(7188, "native@0x1605ca", now = 1_000L)
            assertTrue(StartupInputReadiness.isHubTraditionalBattleSelectionReady(
                7188, "native@0x1605ca", "HUB", now = 2_000L,
            ))
            var dispatched: String? = null
            assertTrue(StartupModeEntryDispatchPolicy.dispatchTraditionalBattleIfReady(
                chooserProofFresh = true,
                paused = false,
                processId = 7188,
                hwnd = "native@0x1605ca",
            ) { dispatched = it; true })
            assertEquals(StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION, dispatched)
        } finally {
            StartupInputReadiness.resetForTest()
        }
    }

    @Test
    fun `same current frame with HUB chooser geometry and menu OCR cannot be MATCHMAKING`() {
        val hubFrame = syntheticHubChooserOverQueueColors()
        assertTrue(MatchmakingSearchVisualPolicy.isVisible(hubFrame), "fixture reproduces the red/dark false-positive")
        assertTrue(HubModeChooserVisualPolicy.isVisible(hubFrame), "four stacked HUB buttons identify the chooser")
        assertEquals("TOURNAMENT", UpstreamScreenStateRecovery.classifyImageForTest("传统对战 酒馆战棋 竞技模式 其他模式", hubFrame))
        assertEquals(
            "hub-mode-chooser-visual-and-text",
            UpstreamScreenStateRecovery.classificationEvidenceForImageTest("传统对战 酒馆战棋 竞技模式 其他模式", hubFrame),
        )
        assertEquals(
            "TOURNAMENT",
            UpstreamScreenStateRecovery.classifyImageForTest("选择套牌 卡牌包 选择套牌", hubFrame),
            "the visible chooser must outrank unrelated global OCR from other UI regions",
        )
        assertEquals(
            "hub-mode-chooser-visual",
            UpstreamScreenStateRecovery.classificationEvidenceForImageTest("选择套牌 卡牌包", hubFrame),
        )
        val chooserEvidence = UpstreamScreenStateRecovery.classificationEvidenceForImageTest(
            "传统对战 酒馆战棋 竞技模式 其他模式", hubFrame,
        )
        val sameFrameActiveQueueEvidence = StartupHubModeChooserPolicy.hasActiveMatchmakingEvidence(
            matchmakingSearchVisual = MatchmakingSearchVisualPolicy.isVisible(hubFrame),
            hubModeChooserVisual = HubModeChooserVisualPolicy.isVisible(hubFrame),
            screenKind = "TOURNAMENT",
            screenMode = "HUB",
            evidence = chooserEvidence,
            modalVisible = false,
            recentActiveMatchmaking = false,
            activeEntryGuard = false,
        )
        assertFalse(
            sameFrameActiveQueueEvidence,
            "the exact four-option chooser explains the same-frame red/dark queue-color false positive",
        )
        assertTrue(
            StartupHubModeChooserPolicy.hasActiveMatchmakingEvidence(
                matchmakingSearchVisual = true,
                hubModeChooserVisual = true,
                screenKind = "TOURNAMENT",
                screenMode = "HUB",
                evidence = chooserEvidence,
                modalVisible = false,
                recentActiveMatchmaking = true,
                activeEntryGuard = false,
            ),
            "independent recent queue evidence remains a hard veto",
        )
        assertTrue(
            StartupHubModeChooserPolicy.canAuthorizeTraditionalBattleSelection(
                purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                currentSessionReady = false,
                screenKind = "TOURNAMENT",
                confidence = 94,
                evidence = "hub-mode-chooser-visual",
                currentMode = "HUB",
                modalVisible = false,
                activeGame = false,
                activeMatchmaking = sameFrameActiveQueueEvidence,
                trustedCurrentWindow = true,
            ),
            "a structural visual proof should remain sufficient for the one traditional-entry action",
        )
        assertTrue(MatchmakingEntryRecoveryPolicy.shouldBlockModeChangingRecovery(true, "PACK_OPENING"))
        assertTrue(MatchmakingEntryRecoveryPolicy.shouldBlockModeChangingRecovery(true, "DECK_SELECTION"))
        assertFalse(MatchmakingEntryRecoveryPolicy.shouldBlockModeChangingRecovery(true, "MATCHMAKING"))
        assertFalse(MatchmakingEntryRecoveryPolicy.shouldBlockModeChangingRecovery(true, "GAMEPLAY"))
        assertFalse(MatchmakingEntryRecoveryPolicy.shouldBlockModeChangingRecovery(false, "PACK_OPENING"))

        // Exercise the actual startup chain: frame classification -> policy ->
        // process/window-bound proof -> final dispatch action. This catches the
        // old failure where TournamentModeStrategy silently fell back to the
        // generic mouse.left tag and the last hard gate rejected the click.
        val ocr = "传统对战 酒馆战棋 竞技模式 其他模式"
        val evidence = UpstreamScreenStateRecovery.classificationEvidenceForImageTest(ocr, hubFrame)
        val activeQueueEvidence = StartupHubModeChooserPolicy.hasActiveMatchmakingEvidence(
            matchmakingSearchVisual = MatchmakingSearchVisualPolicy.isVisible(hubFrame),
            hubModeChooserVisual = HubModeChooserVisualPolicy.isVisible(hubFrame),
            screenKind = UpstreamScreenStateRecovery.classifyImageForTest(ocr, hubFrame),
            screenMode = "HUB",
            evidence = evidence,
            modalVisible = false,
            recentActiveMatchmaking = false,
            activeEntryGuard = false,
        )
        val activeGameFromStaleLatch = StartupGamePhaseEvidencePolicy.hasAuthoritativeActiveGame(
            warModelAuthoritative = false,
            warInProgress = true,
        )
        assertFalse(activeGameFromStaleLatch, "WarEx.inWar with an empty, unbound Power.log is stale state")
        assertTrue(
            StartupGamePhaseEvidencePolicy.hasAuthoritativeActiveGame(
                warModelAuthoritative = true,
                warInProgress = true,
            ),
            "a fresh current-session game model retains its active-game fence",
        )
        val startupPurpose = ScreenRecoveryCapturePurposePolicy.purposeForStateRecovery(
            tournamentMode = false,
            activeGame = activeGameFromStaleLatch,
            mulligan = false,
            terminal = false,
            recentInputIntent = false,
            warModelAuthoritative = false,
            startupProbe = true,
            noActiveQueueEvidence = !activeQueueEvidence,
        )
        assertEquals(ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE, startupPurpose)
        assertTrue(
            StartupHubModeChooserPolicy.canAuthorizeTraditionalBattleSelection(
                purpose = startupPurpose,
                currentSessionReady = false,
                screenKind = UpstreamScreenStateRecovery.classifyImageForTest(ocr, hubFrame),
                confidence = 96,
                evidence = evidence,
                currentMode = "HUB",
                modalVisible = false,
                activeGame = activeGameFromStaleLatch,
                activeMatchmaking = activeQueueEvidence,
                trustedCurrentWindow = true,
            ),
        )
        assertTrue(StartupInputAuthorizationPolicy.allowsHubTraditionalBattleSelection(
            action = StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION,
            processId = 26500,
            hwnd = "current-game-window",
            exactWindowVerified = true,
            freshHubChooserReady = true,
        ), "fresh exact HUB chooser proof is sufficient before Power.log has bytes")
        assertFalse(StartupInputAuthorizationPolicy.allowsHubTraditionalBattleSelection(
            action = "mouse.left",
            processId = 26500,
            hwnd = "current-game-window",
            exactWindowVerified = true,
            freshHubChooserReady = true,
        ))
        assertFalse(StartupInputAuthorizationPolicy.allowsHubTraditionalBattleSelection(
            action = StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION,
            processId = 26501,
            hwnd = "different-window",
            exactWindowVerified = false,
            freshHubChooserReady = true,
        ))
        assertFalse(StartupInputAuthorizationPolicy.allowsHubTraditionalBattleSelection(
            action = StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION,
            processId = 26500,
            hwnd = "current-game-window",
            exactWindowVerified = true,
            freshHubChooserReady = true,
            activeMatchmaking = true,
        ), "a previously fresh chooser proof cannot authorize entry after active queue evidence appears")
        assertFalse(StartupInputAuthorizationPolicy.allowsHubTraditionalBattleSelection(
            action = StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION,
            processId = 26500,
            hwnd = "current-game-window",
            exactWindowVerified = true,
            freshHubChooserReady = true,
            activeGame = true,
        ), "a previously fresh chooser proof cannot authorize entry after gameplay begins")
        // Startup's first capture can be a loading/ad frame. It must neither
        // mint readiness nor stop the bounded probe before the chooser settles.
        val initialLoadingFrame = BufferedImage(1280, 720, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().also { graphics ->
                graphics.color = Color(128, 128, 128)
                graphics.fillRect(0, 0, width, height)
                graphics.dispose()
            }
        }
        assertNull(UpstreamScreenStateRecovery.classifyImageForTest("", initialLoadingFrame))
        StartupInputReadiness.invalidate(101, "hwnd-a")
        assertFalse(StartupInputReadiness.isHubTraditionalBattleSelectionReady(101, "hwnd-a", "HUB", 30_000L))
        assertTrue(StartupScreenProbeRetryPolicy.shouldContinue(30_000L, paused = false))
        assertFalse(ActionDispatchGate.allowForState(
            action = StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION,
            paused = false,
            working = true,
            currentSessionReady = false,
            startupTraditionalBattleSelectionReady = false,
        ), "initial UNKNOWN observation cannot authorize the mode click")

        val now = 70_000L
        StartupInputReadiness.recordHubModeChooser(101, "hwnd-a", now)
        val exactProof = StartupInputReadiness.isHubTraditionalBattleSelectionReady(101, "hwnd-a", "HUB", now + 1)
        val dispatched = java.util.concurrent.atomic.AtomicInteger()
        if (ActionDispatchGate.allowForState(
                action = StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION,
                paused = false,
                working = true,
                currentSessionReady = false,
                startupTraditionalBattleSelectionReady = exactProof,
            )
        ) dispatched.incrementAndGet()
        assertEquals(1, dispatched.get(), "exact Traditional Battle action reaches dispatch")
        assertFalse(ActionDispatchGate.allowForState(
            action = "mouse.left",
            paused = false,
            working = true,
            currentSessionReady = false,
            startupTraditionalBattleSelectionReady = exactProof,
        ), "untyped generic click remains blocked")
        assertFalse(StartupScreenProbeRetryPolicy.shouldContinue(90_000L, paused = false))
    }

    @Test
    fun `notice postcheck preserves exact HUB chooser proof and idle probe can refresh it`() {
        StartupInputReadiness.resetForTest()
        try {
            val frame = syntheticHubChooserOverQueueColors()
            val ocr = "传统对战 酒馆战棋 竞技模式 其他模式"
            val screen = UpstreamScreenStateRecovery.classifyImageForTest(ocr, frame)
            val evidence = UpstreamScreenStateRecovery.classificationEvidenceForImageTest(ocr, frame)
            assertEquals("TOURNAMENT", screen)
            assertEquals("hub-mode-chooser-visual-and-text", evidence)

            val postcheckProof = StartupNoticePostcheckProofPolicy.choose(
                purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                currentSessionReady = false,
                screenKind = screen,
                confidence = 96,
                evidence = evidence,
                currentMode = "HUB",
                modalVisible = false,
                activeGame = false,
                activeMatchmaking = false,
                terminalState = false,
                trustedCurrentWindow = true,
            )
            assertEquals(StartupNoticePostcheckProofPolicy.Proof.HUB_MODE_CHOOSER, postcheckProof)
            StartupInputReadiness.recordHubModeChooser(48336, "native@0x40a0728", now = 90_000L)
            val chooserReady = StartupInputReadiness.isHubTraditionalBattleSelectionReady(
                48336, "native@0x40a0728", "HUB", now = 90_001L,
            )
            assertTrue(chooserReady, "chooser proof is keyed to the exact process, HWND, mode, and fresh observation")
            assertFalse(
                StartupInputReadiness.isMenuReady(48336, "native@0x40a0728", "HUB"),
                "a chooser observation must not become broad online-menu readiness",
            )
            assertTrue(ActionDispatchGate.allowForState(
                action = StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION,
                paused = false,
                working = true,
                currentSessionReady = false,
                startupTraditionalBattleSelectionReady = chooserReady,
            ))

            val idleProbeProof = StartupNoticePostcheckProofPolicy.choose(
                purpose = ScreenRecoveryCapturePurpose.IDLE_CLIENT_PROBE,
                currentSessionReady = false,
                screenKind = screen,
                confidence = 96,
                evidence = evidence,
                currentMode = "HUB",
                modalVisible = false,
                activeGame = false,
                activeMatchmaking = false,
                terminalState = false,
                trustedCurrentWindow = true,
            )
            assertEquals(
                StartupNoticePostcheckProofPolicy.Proof.HUB_MODE_CHOOSER,
                idleProbeProof,
                "a fresh idle probe may refresh only this exact chooser proof",
            )
            assertEquals(
                StartupNoticePostcheckProofPolicy.Proof.NONE,
                StartupNoticePostcheckProofPolicy.choose(
                    purpose = ScreenRecoveryCapturePurpose.IDLE_CLIENT_PROBE,
                    currentSessionReady = false,
                    screenKind = screen,
                    confidence = 96,
                    evidence = evidence,
                    currentMode = "HUB",
                    modalVisible = false,
                    activeGame = false,
                    activeMatchmaking = true,
                    terminalState = false,
                    trustedCurrentWindow = true,
                ),
                "active queue evidence blocks chooser proof",
            )
        } finally {
            StartupInputReadiness.resetForTest()
        }
    }

    @Test
    fun `delayed HUB chooser proof reaches final robot boundary and sends only exact traditional action`() {
        val action = StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION
        StartupInputReadiness.resetForTest()
        try {
            var sentAction: String? = null
            var authorizedAction: String? = null
            var sends = 0
            val noProofSent = RobotInputDispatchBoundary.dispatchIfAuthorized(
                action = action,
                authorize = { candidate ->
                    authorizedAction = candidate
                    ActionDispatchGate.allowForState(
                        action = candidate,
                        paused = false,
                        working = true,
                        currentSessionReady = false,
                        startupTraditionalBattleSelectionReady = false,
                    )
                },
            ) { sends++; sentAction = authorizedAction }
            assertFalse(noProofSent)
            assertEquals(0, sends)

            assertTrue(StartupHubModeChooserPolicy.canAuthorizeTraditionalBattleSelection(
                purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                currentSessionReady = false,
                screenKind = "TOURNAMENT",
                confidence = 96,
                evidence = "hub-mode-chooser-visual-and-text",
                currentMode = "HUB",
                modalVisible = false,
                activeGame = false,
                activeMatchmaking = false,
                trustedCurrentWindow = true,
            ))
            StartupInputReadiness.recordHubModeChooser(47756, "native@0xa6906f4", now = 70_000L)
            val proof = StartupInputReadiness.isHubTraditionalBattleSelectionReady(
                47756,
                "native@0xa6906f4",
                "HUB",
                now = 70_001L,
            )
            assertTrue(proof)

            val sent = RobotInputDispatchBoundary.dispatchIfAuthorized(
                action = action,
                authorize = { candidate ->
                    authorizedAction = candidate
                    ActionDispatchGate.allowForState(
                        action = candidate,
                        paused = false,
                        working = true,
                        currentSessionReady = false,
                        startupTraditionalBattleSelectionReady = proof,
                    )
                },
            ) { sends++; sentAction = authorizedAction }
            assertTrue(sent)
            assertEquals(1, sends, "accepted final Robot boundary invokes the input sink exactly once")
            assertEquals(action, sentAction)

            val genericSent = RobotInputDispatchBoundary.dispatchIfAuthorized(
                action = "mouse.robot",
                authorize = { candidate -> ActionDispatchGate.allowForState(
                    action = candidate,
                    paused = false,
                    working = true,
                    currentSessionReady = false,
                    startupTraditionalBattleSelectionReady = proof,
                ) },
            ) { sends++ }
            assertFalse(genericSent, "chooser proof cannot authorize a generic Robot click")
            assertEquals(1, sends)
        } finally {
            StartupInputReadiness.resetForTest()
        }
    }

    @Test
    fun `conflicting menu text prevents visual queue false positive without chooser geometry`() {
        val redOrnamentFrame = syntheticSearchScreen()
        assertTrue(MatchmakingSearchVisualPolicy.isVisible(redOrnamentFrame))
        assertFalse(HubModeChooserVisualPolicy.isVisible(redOrnamentFrame))
        assertNull(UpstreamScreenStateRecovery.classifyImageForTest("OCR噪声 传统对战", redOrnamentFrame))
    }

    @Test
    fun `fresh search visual short circuits upstream OCR and preserves queue classification`() {
        val search = syntheticSearchScreen()
        assertTrue(MatchmakingSearchVisualPolicy.isVisible(search))
        assertTrue(
            UpstreamScreenStateRecovery.shouldSkipOcrForMatchmakingVisualForTest(
                matchmakingSearchVisual = true,
                hubModeChooserVisual = false,
                modalVisible = false,
            ),
            "an exact search visual must not enter the slow OCR path",
        )
        assertFalse(
            UpstreamScreenStateRecovery.shouldSkipOcrForMatchmakingVisualForTest(
                matchmakingSearchVisual = true,
                hubModeChooserVisual = true,
                modalVisible = false,
            ),
            "HUB chooser geometry must remain on the normal classifier path",
        )
        assertFalse(
            UpstreamScreenStateRecovery.shouldSkipOcrForMatchmakingVisualForTest(
                matchmakingSearchVisual = true,
                hubModeChooserVisual = false,
                modalVisible = true,
            ),
            "centered dialogs must not be hidden by the queue fast path",
        )
        assertEquals("MATCHMAKING", UpstreamScreenStateRecovery.classifyImageForTest("", search))

        val liveSearch = requireNotNull(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/matchmaking-search-live-20261122-080159.png",
            ),
        ).use(ImageIO::read)
        assertTrue(MatchmakingSearchVisualPolicy.isVisible(liveSearch))
        assertTrue(
            ScreenStateRecovery.exactMatchmakingVisualForWatchdogForTest(liveSearch),
            "the generic watchdog callsite must recognize the exact live search frame before OCR",
        )
        assertFalse(
            ScreenStateRecovery.hasCenteredModalPanel(liveSearch),
            "the live 08:01:59 queue frame has no centered dialog and is eligible for the visual fast path",
        )
        assertEquals("MATCHMAKING", UpstreamScreenStateRecovery.classifyImageForTest("", liveSearch))
        val errorModal = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/screen-recovery/start-game-error-dialog-over-deck-selection.png"),
        ).use(ImageIO::read)
        assertFalse(
            ScreenStateRecovery.exactMatchmakingVisualForWatchdogForTest(errorModal),
            "centered dialogs must not enter the generic queue fast path",
        )

        val source = listOf(
            Path.of("src/main/java/club/xiaojiawei/hsscript/status/UpstreamScreenStateRecovery.kt"),
            Path.of("hs-script-app/src/main/java/club/xiaojiawei/hsscript/status/UpstreamScreenStateRecovery.kt"),
        ).first { Files.isRegularFile(it) }
        val text = Files.readString(source)
        val branch = text.indexOf("val queueVisualOcrSkip = shouldSkipOcrForMatchmakingVisual(")
        val ocr = text.indexOf("else -> runOCR(capture, File(TESS_DATA_PATH))", branch.coerceAtLeast(0))
        assertTrue(branch >= 0 && ocr > branch,
            "the production upstream callsite must classify an authorized search visual before OCR")
        assertTrue(text.contains("reason=exact-matchmaking-search-visual"))
        val recoverySource = Files.readString(
            listOf(
                Path.of("src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt"),
                Path.of("hs-script-app/src/main/java/club/xiaojiawei/hsscript/status/ScreenStateRecovery.kt"),
            ).first { Files.isRegularFile(it) },
        )
        assertTrue(
            recoverySource.contains("isExactMatchmakingVisualForWatchdog(capture.image, capture.visual)") &&
                recoverySource.indexOf("SCREEN_RECOVERY_OCR_SKIPPED reason=exact-matchmaking-search-visual") <
                recoverySource.indexOf("runOCR(capture)"),
            "the generic watchdog must classify the exact queue visual before OCR",
        )
        val recoveryDoc = listOf(
            Path.of("hs-script-app/doc/e2e/offline-ocr/screen-recovery.md"),
            Path.of("doc/e2e/offline-ocr/screen-recovery.md"),
        ).first { Files.isRegularFile(it) }.let(Files::readString)
        assertTrue(
            recoveryDoc.contains("both the upstream and generic `ScreenStateRecovery` watchdogs") &&
                recoveryDoc.contains("post-Start deck-completion clicks") &&
                recoveryDoc.contains("SCREEN_RECOVERY_OCR_SKIPPED") &&
                recoveryDoc.contains("no click, cancel, mode change, or restart"),
            "the canonical screen-recovery SOP must preserve the queue fastpath prevention rule",
        )
    }

    @Test
    fun `deck selection fixture clears prior search guard while genuine search still blocks`() {
        val deckPath = "/offline-ocr/screen-recovery/deck-selection-screen.png"
        val deckImage = requireNotNull(javaClass.getResourceAsStream(deckPath)) { "missing fixture $deckPath" }
            .use(ImageIO::read)
        assertFalse(
            ScreenStateRecovery.looksLikeAmazonAppstoreSunsetNoticeVisual(deckImage),
            "the warm deck-selection screen must not be mistaken for the Amazon notice",
        )
        val deckScreen = UpstreamScreenStateRecovery.classifyImageForTest("狂野对战 选择套牌", deckImage)
        assertEquals("DECK_SELECTION", deckScreen)

        LifecycleTrace.markActiveMatchmakingScreenObserved()
        assertTrue(LifecycleTrace.hasRecentActiveMatchmakingScreen())
        LifecycleTrace.clearActiveMatchmakingScreenObserved("fresh-deck-selection-test")
        assertFalse(LifecycleTrace.hasRecentActiveMatchmakingScreen())
        assertEquals(
            MatchmakingInputGuardPolicy.Decision.ALLOW_INPUT,
            MatchmakingInputGuardPolicy.decide(
                observedScreen = deckScreen,
                recentActiveSearchEvidence = LifecycleTrace.hasRecentActiveMatchmakingScreen(),
            ),
        )
        assertEquals(
            MatchmakingInputGuardPolicy.Decision.ALLOW_INPUT,
            MatchmakingInputGuardPolicy.decide(
                observedScreen = "UNKNOWN",
                recentActiveSearchEvidence = LifecycleTrace.hasRecentActiveMatchmakingScreen(),
            ),
            "cleared evidence must not turn an unavailable watchdog screenshot into a false active-search block",
        )

        val searchScreen = UpstreamScreenStateRecovery.classifyImageForTest("", syntheticSearchScreen())
        assertEquals("MATCHMAKING", searchScreen)
        assertEquals(
            MatchmakingInputGuardPolicy.Decision.BLOCK_ACTIVE_SEARCH,
            MatchmakingInputGuardPolicy.decide(
                observedScreen = searchScreen,
                recentActiveSearchEvidence = false,
            ),
        )
    }

    @Test
    fun `casual deck start control wins over false queue colors and retains the normal Start consumer gates`() {
        val deck = loadFixture("casual-deck-selection-false-matchmaking-live-20261203.png")
        val realSearch = loadFixture("beta-live-matchmaking-search-20261122-120541.png")
        assertTrue(MatchmakingSearchVisualPolicy.isVisible(deck), "the production false queue signature is preserved")
        assertTrue(ScreenWatchdog.hasEnabledDeckSelectionStartButton(deck))
        assertEquals(
            ObservedTournamentMode.CASUAL,
            TournamentModeConfirmation.observeImageVisualOnly(deck).observedMode,
        )
        assertEquals("DECK_SELECTION", UpstreamScreenStateRecovery.classifyStartupProbeImageForTest("", deck))
        assertFalse(
            UpstreamScreenStateRecovery.shouldSkipOcrForMatchmakingVisualForTest(
                matchmakingSearchVisual = true,
                hubModeChooserVisual = false,
                modalVisible = false,
                deckSelectionStartControlVisible = true,
            ),
            "a deck Start control must suppress the queue fast path for this same frame",
        )

        assertTrue(MatchmakingSearchVisualPolicy.isVisible(realSearch))
        assertFalse(ScreenWatchdog.hasEnabledDeckSelectionStartButton(realSearch))
        assertTrue(
            UpstreamScreenStateRecovery.shouldSkipOcrForMatchmakingVisualForTest(
                matchmakingSearchVisual = true,
                hubModeChooserVisual = false,
                modalVisible = false,
            ),
            "a genuine search without the deck Start control keeps the fast path",
        )
        assertEquals("MATCHMAKING", UpstreamScreenStateRecovery.classifyStartupProbeImageForTest("", realSearch))

        val freshDeckQueueReconciliation = FreshDeckSelectionQueueReconciliationPolicy.allows(
            screenKind = "DECK_SELECTION",
            confidence = 94,
            evidence = "deck-selection-start-control-visual",
            purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
            expectedRunMode = "CASUAL",
            observedRunMode = "CASUAL",
            foregroundVerified = true,
            exactWindowVerified = true,
            stateStillCurrent = true,
            enabledStartButtonVisible = true,
            modalVisible = false,
            questOverlayVisible = false,
            currentSessionReady = false,
            activeGame = false,
            terminalOrRankFence = false,
            working = true,
            paused = false,
        )
        assertTrue(freshDeckQueueReconciliation)
        assertFalse(
            FreshDeckSelectionQueueReconciliationPolicy.allows(
                screenKind = "DECK_SELECTION", confidence = 94,
                evidence = "deck-selection-start-control-visual",
                purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                expectedRunMode = "CASUAL", observedRunMode = "CASUAL",
                foregroundVerified = true, exactWindowVerified = false, stateStillCurrent = true,
                enabledStartButtonVisible = true, modalVisible = false, questOverlayVisible = false,
                currentSessionReady = false, activeGame = false, terminalOrRankFence = false,
                working = true, paused = false,
            ),
            "a stale or different window cannot clear queue intent",
        )
        assertFalse(
            FreshDeckSelectionQueueReconciliationPolicy.allows(
                screenKind = "DECK_SELECTION", confidence = 94,
                evidence = "deck-selection-start-control-visual",
                purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                expectedRunMode = "CASUAL", observedRunMode = "CASUAL",
                foregroundVerified = true, exactWindowVerified = true, stateStillCurrent = true,
                enabledStartButtonVisible = true, modalVisible = false, questOverlayVisible = false,
                currentSessionReady = false, activeGame = false, terminalOrRankFence = true,
                working = true, paused = false,
            ),
            "rank and terminal fences remain authoritative",
        )

        val workingDirectory = Path.of("").toAbsolutePath().normalize()
        val moduleRoot = sequenceOf(
            workingDirectory,
            workingDirectory.resolve("hs-script-app"),
            workingDirectory.parent?.resolve("hs-script-app"),
        ).filterNotNull().firstOrNull { Files.isDirectory(it.resolve("src")) }
            ?: error("hs-script-app module root was not found from $workingDirectory")
        val recoverySource = Files.readString(moduleRoot.resolve(
            "src/main/java/club/xiaojiawei/hsscript/status/UpstreamScreenStateRecovery.kt",
        ))
        assertTrue(recoverySource.contains("FreshDeckSelectionQueueReconciliationPolicy.allows("))
        assertTrue(recoverySource.contains("LifecycleTrace.clearActiveMatchmakingScreenObserved("))
        assertTrue(
            recoverySource.indexOf("LifecycleTrace.clearActiveMatchmakingScreenObserved(") <
                recoverySource.indexOf("val activeQueueEvidence = StartupHubModeChooserPolicy.hasActiveMatchmakingEvidence("),
            "fresh authorized deck evidence must reconcile the old queue before queue-dependent recovery decisions",
        )

        val pid = 48_163
        val hwnd = "fresh-casual-deck-screenshot-window"
        StartupInputReadiness.resetForTest()
        LifecycleTrace.resetMatchmakingEvidenceForTest()
        try {
            LifecycleTrace.markActiveMatchmakingScreenObserved(now = 30_000L)
            assertTrue(LifecycleTrace.hasRecentMatchmakingInputIntent(now = 30_001L))
            if (freshDeckQueueReconciliation) {
                LifecycleTrace.clearActiveMatchmakingScreenObserved("fresh-authorized-same-window-deck-selection")
            }
            assertFalse(LifecycleTrace.hasRecentMatchmakingInputIntent(now = 30_002L))

            assertTrue(StartupInputReadiness.recordStartupOnlineScreen(
                pid = pid,
                hwnd = hwnd,
                screen = "DECK_SELECTION",
                confidence = 94,
                evidence = "deck-selection-start-control-visual",
                expectedRunMode = "CASUAL",
                observedRunMode = "CASUAL",
                enabledStartButtonVisible = true,
                modalVisible = false,
                foregroundVerified = true,
                now = 31_000L,
            ), "the existing startup consumer records the fresh configured CASUAL Start proof")
            val freshStartProof = StartupInputReadiness.isForegroundVerifiedDeckSelectionReady(pid, hwnd, 31_001L)
            assertTrue(freshStartProof)
            assertFalse(StartupDeckModeNavigationPolicy.requiresClassificationOnly(
                purpose = ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
                screenKind = "DECK_SELECTION",
                freshConfiguredModeStartProof = freshStartProof,
            ))
            var startAcceptedByExistingGate = false
            assertTrue(TournamentModeStrategy.dispatchDeckSelectionRecovery(
                freshStartProofReady = freshStartProof,
                strategyId = "fixture-casual-strategy",
                runMode = club.xiaojiawei.hsscriptbase.enums.RunModeEnum.CASUAL,
                deckSlot = 1,
                selectDeck = { true },
                waitAfterSelection = {},
                startMatching = {
                    startAcceptedByExistingGate = ActionDispatchGate.allowForState(
                        action = "matchmaking.start",
                        paused = false,
                        working = true,
                        currentSessionReady = false,
                        freshDeckSelectionStartReady = freshStartProof,
                    )
                },
            ))
            assertTrue(startAcceptedByExistingGate, "the recovery consumer reaches Start only via its existing input gate")
        } finally {
            StartupInputReadiness.resetForTest()
            LifecycleTrace.resetMatchmakingEvidenceForTest()
        }
    }

    @Test
    fun `fresh queue observation suppresses stale FILL_DECK lifecycle recovery during normal search`() {
        assertTrue(LifecycleTrace.shouldSuppressStateRecoveryForMatchmaking(observedAt = 10_000, now = 10_001))
        assertTrue(LifecycleTrace.shouldSuppressStateRecoveryForMatchmaking(observedAt = 10_000, now = 129_999))
        assertFalse(LifecycleTrace.shouldSuppressStateRecoveryForMatchmaking(observedAt = 10_000, now = 130_000))
        assertFalse(LifecycleTrace.shouldSuppressStateRecoveryForMatchmaking(observedAt = 0, now = 10_001))
    }

    @Test
    fun `v794 exact queue frame supersedes stale FILL_DECK after unknown result probe`() {
        val queue = requireNotNull(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/beta-live-matchmaking-search-20261122-120541.png",
            ),
        ).use(ImageIO::read)
        assertFalse(ScreenStateRecovery.hasCenteredModalPanel(queue))
        assertTrue(MatchmakingSearchVisualPolicy.isVisible(queue))
        assertEquals("MATCHMAKING", UpstreamScreenStateRecovery.classifyImageForTest("", queue))
        assertTrue(ScreenStateRecovery.exactMatchmakingVisualForWatchdogForTest(queue))

        LifecycleTrace.resetMatchmakingEvidenceForTest()
        try {
            // The result probe was UNKNOWN and the lifecycle phase remained
            // FILL_DECK, but this fresh authorized search frame is stronger
            // current evidence. It must preserve the live queue and prevent
            // stale-screen recovery from dispatching clicks/restarts.
            assertTrue(
                MatchmakingQueueLifecycleEvidencePolicy.propagateClassifiedSearchScreenIfAuthorized(
                    screenKind = "MATCHMAKING",
                    captureAuthorized = true,
                    observedAt = 706_510L,
                ),
            )
            assertTrue(LifecycleTrace.hasRecentActiveMatchmakingScreen(706_511L))
            assertTrue(LifecycleTrace.hasRecentMatchmakingInputIntent(706_511L))
            assertTrue(
                LifecycleTrace.shouldSuppressStateRecoveryForMatchmaking(
                    observedAt = 706_510L,
                    now = 706_511L,
                ),
                "the exact current search frame must suppress stale FILL_DECK recovery",
            )
            assertEquals("MATCHMAKING", UpstreamScreenStateRecovery.classifyImageForTest("", queue))
        } finally {
            LifecycleTrace.resetMatchmakingEvidenceForTest()
        }
    }

    @Test
    fun `fresh queue image after bounded proof wait prevents a final Start dispatch`() {
        val queue = requireNotNull(
            javaClass.getResourceAsStream(
                "/offline-ocr/screen-recovery/beta-live-matchmaking-search-20261122-120541.png",
            ),
        ).use(ImageIO::read)
        var dispatches = 0
        assertFalse(
            TournamentModeStrategy.dispatchMatchmakingStartControlAfterFreshProof(
                refreshProof = {
                    Thread.sleep(50L) // model a successful bounded lock wait
                    true
                },
                isAuthorized = {
                    !ScreenStateRecovery.exactMatchmakingVisualForWatchdogForTest(queue)
                },
                dispatchStartControl = { dispatches++; true },
            ),
            "a fresh search frame remains a hard Start veto after proof contention resolves",
        )
        assertEquals(0, dispatches)
    }

    @Test
    fun `authorized visual queue evidence propagates with empty Power log but unknown screen does not`() {
        val queueProbe = ScreenStateRecovery.StartGameErrorDialogProbe(
            state = MatchmakingDialogRecoveryPolicy.Probe.NO_ERROR_DIALOG,
            provider = "VISUAL_SIGNATURE",
            reason = "matchmaking-search-screen-visible",
        )
        assertTrue(
            MatchmakingQueueLifecycleEvidencePolicy.isAuthoritativeActiveSearch(
                queueProbe,
                captureAuthorized = true,
                powerLogLength = 0L,
            ),
            "a verified current-client capture is sufficient while the new session Power.log is empty",
        )

        val unknownProbe = queueProbe.copy(
            state = MatchmakingDialogRecoveryPolicy.Probe.UNKNOWN,
            provider = "LEGACY",
            reason = "ocr-unverified-or-low-confidence",
        )
        assertFalse(
            MatchmakingQueueLifecycleEvidencePolicy.isAuthoritativeActiveSearch(
                unknownProbe,
                captureAuthorized = true,
                powerLogLength = 0L,
            ),
        )
        assertFalse(
            MatchmakingQueueLifecycleEvidencePolicy.isAuthoritativeActiveSearch(
                queueProbe,
                captureAuthorized = false,
                powerLogLength = 0L,
            ),
        )
    }

    private fun beginTerminalCleanup() = run {
        MandatoryRankSurrenderGuard.begin("game-123:self")
        val capability = requireNotNull(
            MandatoryRankSurrenderGuard.authorizeTerminalCleanup(
                CurrentGameSurrenderTerminalEvidence(
                    gameIdentity = "game-123:self",
                    ownEntityId = "self",
                    opponentEntityId = "opponent",
                    ownPlayState = "CONCEDED",
                    opponentPlayState = "WON",
                    finalGameOver = true,
                    complete = true,
                ),
            ),
        )
        assertTrue(MandatoryRankSurrenderGuard.confirmCompleted("POWERLOG_TERMINAL", capability))
        capability
    }

    private fun loadFixture(name: String) = ImageIO.read(
        requireNotNull(javaClass.getResourceAsStream("/offline-ocr/screen-recovery/$name")),
    )

    private fun syntheticSearchScreen(): BufferedImage =
        BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().also { graphics ->
                graphics.color = Color(44, 44, 44)
                graphics.fillRect(0, 0, width, height)
                graphics.color = Color(205, 35, 12)
                graphics.fillRect((width * .41).toInt(), (height * .28).toInt(), (width * .20).toInt(), (height * .38).toInt())
                graphics.color = Color(239, 190, 67)
                graphics.fillRect((width * .45).toInt(), (height * .80).toInt(), (width * .14).toInt(), (height * .09).toInt())
                graphics.color = Color(30, 30, 30)
                graphics.fillRect((width * .61).toInt(), (height * .84).toInt(), (width * .13).toInt(), (height * .12).toInt())
                graphics.dispose()
            }
        }

    private fun syntheticHubChooserOverQueueColors(): BufferedImage = syntheticSearchScreen().apply {
        createGraphics().also { graphics ->
            graphics.color = Color(232, 218, 194)
            listOf(.285, .365, .445, .495).forEach { y ->
                graphics.fillRect((width * .39).toInt(), (height * y).toInt(), (width * .22).toInt(), (height * .035).toInt())
            }
            graphics.dispose()
        }
    }
}
