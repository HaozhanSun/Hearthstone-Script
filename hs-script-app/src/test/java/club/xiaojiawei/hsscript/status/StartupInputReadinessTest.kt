package club.xiaojiawei.hsscript.status

import java.awt.Point
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StartupInputReadinessTest {
    @AfterEach
    fun reset() = StartupInputReadiness.resetForTest()

    @Test
    fun `online readiness is bound to the exact live process and window`() {
        StartupInputReadiness.recordOnlineMenu(101, "hwnd-a", "TOURNAMENT", modalVisible = false)

        assertTrue(StartupInputReadiness.isMenuReady(101, "hwnd-a", "TOURNAMENT"))
        assertFalse(StartupInputReadiness.isMenuReady(101, "hwnd-a", "LOGIN"))
        assertFalse(StartupInputReadiness.isMenuReady(102, "hwnd-a", "TOURNAMENT"))
        assertFalse(StartupInputReadiness.isMenuReady(101, "hwnd-b", "TOURNAMENT"))

        StartupInputReadiness.recordOnlineMenu(101, "hwnd-a", "HOME", modalVisible = true)
        assertFalse(StartupInputReadiness.isMenuReady(101, "hwnd-a", "TOURNAMENT"))
    }

    @Test
    fun `fresh enabled deck selection proof grants only matchmaking start with empty Power log`() {
        assertTrue(
            StartupInputReadiness.recordDeckSelectionStart(
                pid = 101,
                hwnd = "hwnd-a",
                confidence = 100,
                evidence = "deck-selection-title-roi",
                expectedRunMode = "WILD",
                observedRunMode = "WILD",
                enabledStartButtonVisible = true,
                modalVisible = false,
                now = 10_000L,
            ),
        )
        val proof = StartupInputReadiness.isDeckSelectionStartReady(101, "hwnd-a", 10_001L)
        assertTrue(proof)
        assertFalse(StartupInputReadiness.isMenuReady(101, "hwnd-a", "TOURNAMENT"))

        assertTrue(
            StartupInputAuthorizationPolicy.allows(
                action = "matchmaking.start",
                currentSessionReady = false,
                freshOnlineMenuReady = false,
                freshDeckSelectionStartReady = proof,
            ),
            "an authorized deck-selection capture can start a match before Power.log has bytes",
        )
        assertFalse(
            StartupInputAuthorizationPolicy.allows(
                action = "matchmaking.start",
                currentSessionReady = true,
                freshOnlineMenuReady = false,
            ),
            "a stale Power.log/current-session signal cannot substitute for mode proof",
        )
        listOf("mouse.left", "strategy.card.play", "surrender.request").forEach { action ->
            assertFalse(
                StartupInputAuthorizationPolicy.allows(
                    action = action,
                    currentSessionReady = false,
                    freshOnlineMenuReady = false,
                    freshDeckSelectionStartReady = proof,
                ),
                "deck-selection readiness must not authorize $action",
            )
        }
        assertFalse(StartupInputReadiness.isDeckSelectionStartReady(102, "hwnd-a", 10_001L))
        assertFalse(StartupInputReadiness.isDeckSelectionStartReady(101, "hwnd-b", 10_001L))
        assertFalse(
            StartupInputReadiness.isDeckSelectionStartReady(
                101,
                "hwnd-a",
                10_000L + StartupInputReadiness.DECK_SELECTION_START_PROOF_MAX_AGE_MS + 1,
            ),
        )
    }

    @Test
    fun `pre-session deck selection requires foreground configured-mode proof not start proof alone`() {
        // RC regression: empty Power.log, fresh CASUAL deck-selection proof,
        // recovery applied, then matchmaking.select-deck was blocked as
        // startup-screen-not-confirmed on every retry.
        assertTrue(
            StartupInputReadiness.recordDeckSelectionStart(
                pid = 39676,
                hwnd = "native@0x30f70",
                confidence = 94,
                evidence = "deck-selection-start-control-visual",
                expectedRunMode = "CASUAL",
                observedRunMode = "CASUAL",
                enabledStartButtonVisible = true,
                modalVisible = false,
                foregroundVerified = true,
                now = 10_000L,
            ),
        )
        val startProof = StartupInputReadiness.isDeckSelectionStartReady(39676, "native@0x30f70", 12_200L)
        val selectProof = StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
            39676, "native@0x30f70", "CASUAL", 12_200L,
        )
        assertTrue(startProof)
        assertTrue(selectProof)
        assertTrue(
            StartupInputAuthorizationPolicy.allows(
                action = "matchmaking.select-deck",
                currentSessionReady = false,
                freshOnlineMenuReady = false,
                freshDeckSelectionStartReady = startProof,
                freshDeckSelectionSelectReady = selectProof,
            ),
            "foreground configured-mode deck proof authorizes pre-session deck selection",
        )
        assertFalse(
            StartupInputAuthorizationPolicy.allows(
                action = "matchmaking.select-deck",
                currentSessionReady = false,
                freshOnlineMenuReady = false,
                freshDeckSelectionStartReady = startProof,
            ),
            "the Start-only proof alone must not authorize deck selection",
        )
        listOf("mouse.left", "matchmaking.start", "strategy.card.play").forEach { action ->
            assertFalse(
                StartupInputAuthorizationPolicy.allows(
                    action = action,
                    currentSessionReady = false,
                    freshOnlineMenuReady = false,
                    freshDeckSelectionSelectReady = selectProof,
                ),
                "deck select proof must not authorize $action",
            )
        }
        assertFalse(
            StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                39676, "native@0x30f70", "WILD", 12_200L,
            ),
            "wrong configured mode has no select proof",
        )
        assertFalse(
            StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                999, "native@0x30f70", "CASUAL", 12_200L,
            ),
        )
        assertFalse(
            StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                39676, "other", "CASUAL", 12_200L,
            ),
        )
        assertFalse(
            StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                39676, "native@0x30f70", "CASUAL",
                10_000L + StartupInputReadiness.DECK_SELECTION_START_PROOF_MAX_AGE_MS + 1,
            ),
            "expired deck proof has no select proof",
        )
        // A non-foreground capture mints Start proof but no select proof.
        StartupInputReadiness.recordDeckSelectionStart(
            pid = 39676,
            hwnd = "native@0x30f70",
            confidence = 94,
            evidence = "deck-selection-start-control-visual",
            expectedRunMode = "CASUAL",
            observedRunMode = "CASUAL",
            enabledStartButtonVisible = true,
            modalVisible = false,
            foregroundVerified = false,
            now = 20_000L,
        )
        assertTrue(StartupInputReadiness.isDeckSelectionStartReady(39676, "native@0x30f70", 20_001L))
        assertFalse(
            StartupInputReadiness.isForegroundVerifiedConfiguredModeDeckSelectionReady(
                39676, "native@0x30f70", "CASUAL", 20_001L,
            ),
        )
    }

    @Test
    fun `manual selector authorization requires a fresh foreground verified deck capture`() {
        StartupInputReadiness.recordDeckSelectionStart(
            pid = 901,
            hwnd = "game-901",
            confidence = 100,
            evidence = "deck-selection-title-roi",
            expectedRunMode = "CASUAL",
            observedRunMode = "CASUAL",
            enabledStartButtonVisible = true,
            modalVisible = false,
            now = 30_000L,
        )
        assertFalse(StartupInputReadiness.isForegroundVerifiedDeckSelectionReady(901, "game-901", 30_001L))
        StartupInputReadiness.recordDeckSelectionStart(
            pid = 901,
            hwnd = "game-901",
            confidence = 100,
            evidence = "deck-selection-start-control-visual",
            expectedRunMode = "CASUAL",
            observedRunMode = "CASUAL",
            enabledStartButtonVisible = true,
            modalVisible = false,
            foregroundVerified = true,
            now = 30_002L,
        )
        assertTrue(StartupInputReadiness.isForegroundVerifiedDeckSelectionReady(901, "game-901", 30_003L))
        assertFalse(StartupInputReadiness.isForegroundVerifiedDeckSelectionReady(902, "game-901", 30_003L))
        assertFalse(StartupInputReadiness.isForegroundVerifiedDeckSelectionReady(901, "other", 30_003L))
        assertFalse(StartupInputReadiness.isForegroundVerifiedDeckSelectionReady(
            901, "game-901", 30_002L + StartupInputReadiness.DECK_SELECTION_START_PROOF_MAX_AGE_MS + 1,
        ))
    }

    @Test
    fun `recent confirmed selector mode alone cannot authorize matchmaking start`() {
        StartupInputReadiness.recordSelectedTournamentMode(101, "hwnd-a", "WILD", now = 20_000L)
        val permit = StartupInputReadiness.hasSelectedTournamentModeStartPermit(
            101, "hwnd-a", "WILD", now = 20_001L,
        )
        assertTrue(permit)
        assertFalse(StartupInputAuthorizationPolicy.allows(
            action = "matchmaking.start",
            currentSessionReady = false,
            freshOnlineMenuReady = false,
            selectedModeStartPermitValid = permit,
        ), "a selector click/observation without a fresh enabled deck Start control cannot queue")
        assertTrue(StartupInputReadiness.recordDeckSelectionStart(
            pid = 101,
            hwnd = "hwnd-a",
            confidence = 96,
            evidence = "deck-selection-start-control-visual",
            expectedRunMode = "WILD",
            observedRunMode = "UNKNOWN",
            enabledStartButtonVisible = true,
            modalVisible = false,
            now = 20_002L,
        ), "unknown title OCR may use the independent same-window selected-mode permit")
        assertTrue(StartupInputAuthorizationPolicy.allows(
            action = "matchmaking.start",
            currentSessionReady = false,
            freshOnlineMenuReady = false,
            freshDeckSelectionStartReady = StartupInputReadiness.isDeckSelectionStartReady(
                101, "hwnd-a", 20_003L,
            ),
            selectedModeStartPermitValid = permit,
        ))
        assertFalse(StartupInputAuthorizationPolicy.allows(
            action = "strategy.card.play",
            currentSessionReady = false,
            freshOnlineMenuReady = false,
            selectedModeStartPermitValid = permit,
        ), "selected mode permit is exclusive to queue Start")
        assertFalse(StartupInputReadiness.hasSelectedTournamentModeStartPermit(
            101, "hwnd-a", "STANDARD", now = 20_001L,
        ))
        assertFalse(StartupInputReadiness.hasSelectedTournamentModeStartPermit(
            102, "hwnd-a", "WILD", now = 20_001L,
        ))
        assertFalse(StartupInputReadiness.hasSelectedTournamentModeStartPermit(
            101, "hwnd-a", "WILD",
            now = 20_000L + StartupInputReadiness.SELECTED_MODE_START_PERMIT_MAX_AGE_MS + 1,
        ))
        StartupInputReadiness.clearSelectedTournamentMode(101, "hwnd-a")
        assertFalse(StartupInputReadiness.hasSelectedTournamentModeStartPermit(101, "hwnd-a", "WILD", 20_002L))
    }

    @Test
    fun `fresh matching casual deck title survives transient unknown probe but remains identity and time bound`() {
        val pid = 38624
        val hwnd = "casual-deck-window"
        assertTrue(StartupInputReadiness.recordStartupOnlineScreen(
            pid = pid,
            hwnd = hwnd,
            screen = "DECK_SELECTION",
            confidence = 96,
            evidence = "deck-selection-start-control-visual",
            expectedRunMode = "CASUAL",
            observedRunMode = "CASUAL",
            enabledStartButtonVisible = true,
            modalVisible = false,
            now = 10_000L,
        ))
        assertTrue(StartupInputReadiness.hasSelectedTournamentModeStartPermit(
            pid, hwnd, "CASUAL", now = 10_001L,
        ), "the explicit configured deck-page title records same-window mode identity")

        // A transient capture/classification miss clears its screen proof but
        // must retain the separately observed mode identity for a fresh retry.
        StartupInputReadiness.invalidateScreenProofPreservingSelectedMode(pid, hwnd)
        assertTrue(StartupInputReadiness.recordStartupOnlineScreen(
            pid = pid,
            hwnd = hwnd,
            screen = "DECK_SELECTION",
            confidence = 96,
            evidence = "deck-selection-start-control-visual",
            expectedRunMode = "CASUAL",
            observedRunMode = "UNKNOWN",
            enabledStartButtonVisible = true,
            modalVisible = false,
            foregroundVerified = true,
            now = 10_500L,
        ))
        val freshStart = StartupInputReadiness.isForegroundVerifiedDeckSelectionReady(pid, hwnd, 10_501L)
        assertTrue(freshStart)
        assertTrue(ActionDispatchGate.allowForState(
            action = "matchmaking.start",
            paused = false,
            working = true,
            currentSessionReady = false,
            freshDeckSelectionStartReady = freshStart,
        ), "the real dispatch gate accepts only the new exact deck-page proof")
        assertFalse(ActionDispatchGate.allowForState(
            action = "matchmaking.start",
            paused = false,
            working = true,
            currentSessionReady = false,
            freshDeckSelectionStartReady = StartupInputReadiness.isDeckSelectionStartReady(999, hwnd, 10_501L),
        ))

        // A visible contradictory mode, terminal/replacement invalidation, or
        // age expiry still revokes authority.
        assertFalse(StartupInputReadiness.recordStartupOnlineScreen(
            pid = pid,
            hwnd = hwnd,
            screen = "DECK_SELECTION",
            confidence = 96,
            evidence = "deck-selection-start-control-visual",
            expectedRunMode = "CASUAL",
            observedRunMode = "WILD",
            enabledStartButtonVisible = true,
            modalVisible = false,
            now = 10_600L,
        ))
        assertFalse(StartupInputReadiness.hasSelectedTournamentModeStartPermit(pid, hwnd, "CASUAL", 10_601L))
        assertFalse(StartupInputReadiness.isDeckSelectionStartReady(pid, hwnd, 10_601L))

        assertTrue(StartupInputReadiness.recordStartupOnlineScreen(
            pid = pid, hwnd = hwnd, screen = "DECK_SELECTION", confidence = 96,
            evidence = "deck-selection-start-control-visual", expectedRunMode = "CASUAL",
            observedRunMode = "CASUAL", enabledStartButtonVisible = true, modalVisible = false,
            now = 20_000L,
        ))
        StartupInputReadiness.invalidate(pid, hwnd)
        assertFalse(StartupInputReadiness.hasSelectedTournamentModeStartPermit(pid, hwnd, "CASUAL", 20_001L))
        assertTrue(StartupInputReadiness.recordStartupOnlineScreen(
            pid = pid, hwnd = hwnd, screen = "DECK_SELECTION", confidence = 96,
            evidence = "deck-selection-start-control-visual", expectedRunMode = "CASUAL",
            observedRunMode = "CASUAL", enabledStartButtonVisible = true, modalVisible = false,
            now = 30_000L,
        ))
        assertFalse(StartupInputReadiness.hasSelectedTournamentModeStartPermit(
            pid, hwnd, "CASUAL", 30_000L + StartupInputReadiness.SELECTED_MODE_START_PERMIT_MAX_AGE_MS + 1,
        ))
    }

    @Test
    fun `fresh deck proof can be reminted after the post-result completion chain`() {
        StartupInputReadiness.recordSelectedTournamentMode(101, "hwnd-a", "WILD", now = 10_000L)
        assertTrue(StartupInputReadiness.recordDeckSelectionStart(
            pid = 101,
            hwnd = "hwnd-a",
            confidence = 94,
            evidence = "deck-selection-start-control-visual",
            expectedRunMode = "WILD",
            observedRunMode = "UNKNOWN",
            enabledStartButtonVisible = true,
            modalVisible = false,
            now = 10_001L,
        ))
        assertFalse(
            StartupInputReadiness.isDeckSelectionStartReady(
                101, "hwnd-a", 10_001L + StartupInputReadiness.DECK_SELECTION_START_PROOF_MAX_AGE_MS + 1,
            ),
            "the original proof must expire instead of being stretched across completion clicks",
        )
        assertTrue(StartupInputReadiness.recordDeckSelectionStart(
            pid = 101,
            hwnd = "hwnd-a",
            confidence = 94,
            evidence = "deck-selection-start-control-visual",
            expectedRunMode = "WILD",
            observedRunMode = "UNKNOWN",
            enabledStartButtonVisible = true,
            modalVisible = false,
            now = 20_000L,
        ))
        assertTrue(StartupInputReadiness.isDeckSelectionStartReady(101, "hwnd-a", 20_001L))
    }

    @Test
    fun `deck start proof survives stale game phase and is independent of pre-match rank`() {
        assertTrue(
            StartupInputReadiness.recordDeckSelectionStart(
                pid = 50992,
                hwnd = "exact-game-window",
                confidence = 96,
                evidence = "deck-selection-title-roi",
                expectedRunMode = "WILD",
                observedRunMode = "WILD",
                enabledStartButtonVisible = true,
                modalVisible = false,
                now = 50_000L,
            ),
        )
        val proof = StartupInputReadiness.isDeckSelectionStartReady(50992, "exact-game-window", 50_100L)

        // Rank 9 and an unrecognized pre-match rank are both irrelevant until
        // CREATE_GAME reaches the in-game mulligan preflight.
        listOf("rank-9", "unknown-rank").forEach { rankObservation ->
            assertTrue(
                StartupInputAuthorizationPolicy.allowsDeckSelectionStart(
                    action = "matchmaking.start",
                    processId = 50992,
                    hwnd = "exact-game-window",
                    exactWindowVerified = true,
                    freshDeckSelectionStartReady = proof,
                ),
                "$rankObservation cannot veto the exact, fresh deck-selection Start proof",
            )
        }
        assertFalse(
            StartupInputAuthorizationPolicy.allowsDeckSelectionStart(
                action = "mouse.left",
                processId = 50992,
                hwnd = "exact-game-window",
                exactWindowVerified = true,
                freshDeckSelectionStartReady = proof,
            ),
            "the proof is exclusive to queue Start",
        )
        assertFalse(
            StartupInputAuthorizationPolicy.allowsDeckSelectionStart(
                action = "matchmaking.start",
                processId = 50992,
                hwnd = "other-window",
                exactWindowVerified = false,
                freshDeckSelectionStartReady = proof,
            ),
            "a different or unverified game window cannot use the proof",
        )
    }

    @Test
    fun `empty current Power log permits mode input only after fresh online HUB proof`() {
        val startupPurpose = ScreenRecoveryCapturePurposePolicy.purposeForStateRecovery(
            tournamentMode = false,
            activeGame = false,
            mulligan = false,
            terminal = false,
            recentInputIntent = false,
            warModelAuthoritative = false,
            startupProbe = true,
            noActiveQueueEvidence = true,
        )
        assertEquals(ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE, startupPurpose)
        val startupCaptureAuthorized = ScreenRecoveryCapturePurposePolicy
            .allowsPreSessionStartupClientProbe(startupPurpose, currentSessionReady = false)
        assertTrue(startupCaptureAuthorized)
        assertNull(
            ScreenRecoveryCapturePurposePolicy.preflightRejectionReason(
                currentSessionReady = false,
                preSessionQueueModalAuthorized = false,
                preSessionMatchmakingAuthorized = false,
                preSessionStartupClientProbeAuthorized = startupCaptureAuthorized,
            ),
        )
        assertFalse(
            club.xiaojiawei.hsscript.status.CurrentGameScreenReadinessPolicy.isReady(
                gameWindowVerified = true,
                attachedPowerLogPath = "D:/Logs/session/Power.log",
                currentSessionPowerLogPath = "D:/Logs/session/Power.log",
                powerLogLength = 0L,
            ),
        )

        // This proof is only recorded by the startup-probe classifier after an
        // exact current-PID/HWND foreground capture; it is independent of log readiness.
        StartupInputReadiness.recordOnlineMenu(101, "hwnd-a", "HOME", modalVisible = false)
        val hubProof = StartupInputReadiness.isMenuReady(101, "hwnd-a", "HUB")
        assertTrue(hubProof)
        assertTrue(
            ActionDispatchGate.allowForState(
                action = "mouse.left",
                paused = false,
                working = true,
                currentSessionReady = false,
                freshOnlineMenuReady = hubProof,
            ),
            "a fresh positive online HUB observation breaks the Power.log-before-start cycle",
        )
    }

    @Test
    fun `reconnect and unknown observations never create online HUB dispatch proof`() {
        StartupInputReadiness.recordOnlineMenu(101, "hwnd-a", "RECONNECT", modalVisible = false)
        assertFalse(StartupInputReadiness.isMenuReady(101, "hwnd-a", "HUB"))
        assertFalse(
            ActionDispatchGate.allowForState(
                action = "mouse.left",
                paused = false,
                working = true,
                currentSessionReady = false,
                freshOnlineMenuReady = StartupInputReadiness.isMenuReady(101, "hwnd-a", "HUB"),
            ),
            "reconnect prompts need their separate exact one-shot permit",
        )

        StartupInputReadiness.recordOnlineMenu(101, "hwnd-a", "UNKNOWN", modalVisible = false)
        assertFalse(StartupInputReadiness.isMenuReady(101, "hwnd-a", "HUB"))
        assertFalse(
            ActionDispatchGate.allowForState(
                action = "mouse.left",
                paused = false,
                working = true,
                currentSessionReady = false,
                freshOnlineMenuReady = StartupInputReadiness.isMenuReady(101, "hwnd-a", "HUB"),
            ),
        )
    }

    @Test
    fun `fresh exact HUB chooser proof dispatches only Traditional Battle selection`() {
        val now = 50_000L
        val actionCount = java.util.concurrent.atomic.AtomicInteger()
        StartupInputReadiness.recordHubModeChooser(101, "hwnd-a", now)
        val exactProof = StartupInputReadiness.isHubTraditionalBattleSelectionReady(101, "hwnd-a", "HUB", now + 1)

        if (ActionDispatchGate.allowForState(
                action = StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION,
                paused = false,
                working = true,
                currentSessionReady = false,
                startupTraditionalBattleSelectionReady = exactProof,
            )
        ) actionCount.incrementAndGet()
        assertEquals(1, actionCount.get(), "the verified intended action reaches the dispatch boundary")
        assertFalse(ActionDispatchGate.allowForState(
            action = "mouse.left",
            paused = false,
            working = true,
            currentSessionReady = false,
            startupTraditionalBattleSelectionReady = exactProof,
        ), "the proof cannot authorize generic input")
        assertFalse(ActionDispatchGate.allowForState(
            action = "matchmaking.start",
            paused = false,
            working = true,
            currentSessionReady = false,
            startupTraditionalBattleSelectionReady = exactProof,
        ), "the chooser proof cannot authorize matchmaking")
        assertFalse(ActionDispatchGate.allowForState(
            action = "surrender.request",
            paused = false,
            working = true,
            currentSessionReady = false,
            startupTraditionalBattleSelectionReady = exactProof,
        ), "the startup exception does not bypass rank/surrender capabilities")
        assertFalse(StartupInputReadiness.isHubTraditionalBattleSelectionReady(102, "hwnd-a", "HUB", now + 1))
        assertFalse(StartupInputReadiness.isHubTraditionalBattleSelectionReady(101, "hwnd-b", "HUB", now + 1))
        assertFalse(StartupInputReadiness.isHubTraditionalBattleSelectionReady(101, "hwnd-a", "TOURNAMENT", now + 1))
        assertFalse(StartupInputReadiness.isHubTraditionalBattleSelectionReady(
            101, "hwnd-a", "HUB", now + StartupInputReadiness.HUB_MODE_CHOOSER_PROOF_MAX_AGE_MS + 1,
        ))
        StartupInputReadiness.recordOnlineMenu(101, "hwnd-a", "UNKNOWN", modalVisible = false, now = now + 2)
        assertFalse(StartupInputReadiness.isHubTraditionalBattleSelectionReady(101, "hwnd-a", "HUB", now + 3))
    }

    @Test
    fun `HUB chooser proof remains valid through 30 seconds and expires after`() {
        val observedAt = 80_000L
        StartupInputReadiness.recordHubModeChooser(101, "hwnd-a", observedAt)

        assertEquals(30_000L, StartupInputReadiness.HUB_MODE_CHOOSER_PROOF_MAX_AGE_MS)
        assertTrue(StartupInputReadiness.isHubTraditionalBattleSelectionReady(
            101, "hwnd-a", "HUB", observedAt + 30_000L,
        ), "the bounded proof remains usable at its maximum age")
        assertFalse(StartupInputReadiness.isHubTraditionalBattleSelectionReady(
            101, "hwnd-a", "HUB", observedAt + 30_001L,
        ), "expired chooser proof must not reach the scheduled callback")
    }

    @Test
    fun `pre-session reconnect permission is one exact short-lived control for one process`() {
        val point = Point(960, 650)
        assertTrue(StartupInputReadiness.issueReconnectPermit(101, "hwnd-a", point, now = 1_000L))
        assertTrue(StartupInputReadiness.reconnectPermitMatches(101, "hwnd-a", point, now = 1_001L))
        assertFalse(StartupInputReadiness.reconnectPermitMatches(102, "hwnd-a", point, now = 1_001L))
        assertFalse(StartupInputReadiness.reconnectPermitMatches(101, "hwnd-a", Point(960, 651), now = 1_001L))
        assertFalse(
            StartupInputReadiness.reconnectPermitMatches(
                101,
                "hwnd-a",
                point,
                now = 1_000L + StartupInputReadiness.RECONNECT_PERMIT_LIFETIME_MS + 1,
            ),
        )
        assertTrue(StartupInputReadiness.consumeReconnectPermit(101, "hwnd-a", point, now = 1_001L))
        assertFalse(StartupInputReadiness.hasReconnectPermit(now = 1_002L))
    }

    @Test
    fun `only a fresh exact reconnect prompt can issue recovery input permission`() {
        assertTrue(
            StartupInputAuthorizationPolicy.mayIssuePreSessionReconnectPermit(
                screenKind = "RECONNECT",
                currentSessionReady = false,
                activeGame = false,
                activeMatchmaking = false,
                freshCapture = true,
                exactWindowAndForeground = true,
            ),
        )
        assertFalse(
            StartupInputAuthorizationPolicy.mayIssuePreSessionReconnectPermit(
                screenKind = "SERVER_UNAVAILABLE",
                currentSessionReady = false,
                activeGame = false,
                activeMatchmaking = false,
                freshCapture = true,
                exactWindowAndForeground = true,
            ),
            "Yogg is a non-game server outage and never grants reconnect input",
        )
        assertFalse(
            StartupInputAuthorizationPolicy.mayIssuePreSessionReconnectPermit(
                screenKind = "RECONNECT",
                currentSessionReady = false,
                activeGame = false,
                activeMatchmaking = true,
                freshCapture = true,
                exactWindowAndForeground = true,
            ),
        )
        assertFalse(
            StartupInputAuthorizationPolicy.mayIssuePreSessionReconnectPermit(
                screenKind = "RECONNECT",
                currentSessionReady = false,
                activeGame = false,
                activeMatchmaking = false,
                freshCapture = true,
                exactWindowAndForeground = false,
            ),
        )
    }
}
