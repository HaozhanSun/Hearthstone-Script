package club.xiaojiawei.hsscript.strategy.mode

import club.xiaojiawei.hsscript.status.BetaScheduledDeckSelectionPermit
import club.xiaojiawei.hsscript.status.StartupInputAuthorizationPolicy
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeckSelectionDispatchPolicyTest {
    @Test
    fun `queue start requires both deck navigation inputs to be accepted`() {
        assertEquals(
            DeckSelectionDispatchPolicy.Decision.ALLOW_START,
            DeckSelectionDispatchPolicy.decide(deckPageAccepted = true, deckSlotAccepted = true),
        )
        assertTrue(DeckSelectionDispatchPolicy.allowsStart(true, true))
        assertEquals(
            DeckSelectionDispatchPolicy.Decision.BLOCK_DECK_PAGE_INPUT,
            DeckSelectionDispatchPolicy.decide(deckPageAccepted = false, deckSlotAccepted = true),
        )
        assertFalse(DeckSelectionDispatchPolicy.allowsStart(false, true))
        assertEquals(
            DeckSelectionDispatchPolicy.Decision.BLOCK_DECK_SLOT_INPUT,
            DeckSelectionDispatchPolicy.decide(deckPageAccepted = true, deckSlotAccepted = false),
        )
        assertFalse(DeckSelectionDispatchPolicy.allowsStart(true, false))
    }

    @Test
    fun `production consumers stop before start when the selection transaction is rejected`() {
        val root = sourceRoot()
        val tournament = Files.readString(root.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "strategy", "mode",
            "TournamentModeStrategy.kt",
        )))
        val friendly = Files.readString(root.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "strategy", "mode",
            "FriendlyModeStrategy.kt",
        )))
        val upstream = Files.readString(root.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "status",
            "UpstreamScreenStateRecovery.kt",
        )))

        assertTrue(tournament.contains("if (!selectDeckForScheduledBetaStartup(runMode, deckStrategy, expectedDeckSlot))"))
        val recoveryConsumer = tournament.substringAfter("fun recoverDeckSelectionAndStart() {")
            .substringBefore("fun resumeAfterTerminalDeckSelection()")
        assertTrue(recoveryConsumer.contains("dispatchDeckSelectionRecovery("))
        assertTrue(recoveryConsumer.contains("selectDeckForScheduledBetaStartup(runMode, deckStrategy, slot)"))
        assertTrue(tournament.contains("if (!selectDeck())"))
        assertTrue(tournament.substringAfter("internal fun dispatchDeckSelectionRecovery(")
            .substringBefore("fun resumeAfterTerminalDeckSelection()")
            .contains("if (!selectDeck())"))
        assertTrue(friendly.contains("if (!TournamentModeStrategy.selectDeck(it))"))
        assertTrue(friendly.indexOf("if (!TournamentModeStrategy.selectDeck(it))") < friendly.indexOf("startMatching()"))
        assertTrue(tournament.contains("DeckSelectionDispatchPolicy.decide(deckPageAccepted, slotAccepted)"))
        assertTrue(tournament.contains("decision == DeckSelectionDispatchPolicy.Decision.ALLOW_START"))
        assertTrue(tournament.contains("DeckSelectionInputPermit.issue("))
        assertTrue(tournament.contains("DeckSelectionInputPermit.invalidate()"))
        assertTrue(tournament.contains("DeckSelectionInputPermit.consume("))
        assertTrue(tournament.contains("reason=deck-selection-input-proof-missing"))
    }

    @Test
    fun `recovery consumer runs the scoped selector before Start and stops on rejected selection`() {
        val root = sourceRoot()
        val tournament = java.nio.file.Files.readString(root.resolve(java.nio.file.Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "strategy", "mode",
            "TournamentModeStrategy.kt",
        )))
        val recoveryConsumer = tournament.substringAfter("fun recoverDeckSelectionAndStart() {")
            .substringBefore("fun resumeAfterTerminalDeckSelection()")
        assertTrue(recoveryConsumer.contains("selectDeckForScheduledBetaStartup(runMode, deckStrategy, slot)"))

        val context = BetaScheduledDeckSelectionPermit.Context(
            action = BetaScheduledDeckSelectionPermit.PAGE_ACTION,
            betaChannel = true,
            strategyId = "scheduled-wild",
            configuredMode = "WILD",
            deckSlot = 1,
            expectedDeckSlot = 1,
            pid = 42,
            hwnd = "hwnd-42",
            exactWindowVerified = true,
            freshForegroundSelector = true,
            paused = false,
            working = true,
            currentSessionReady = false,
            freshOnlineMenuReady = false,
            activeGame = false,
            activeMatchmaking = false,
            terminal = false,
            rankBarrierPending = false,
            nowEpochMs = 10_000L,
        )
        var selectorDispatches = 0
        var startDispatches = 0
        val denied = TournamentModeStrategy.dispatchDeckSelectionRecovery(
            freshStartProofReady = true,
            strategyId = "scheduled-wild",
            runMode = RunModeEnum.WILD,
            deckSlot = 1,
            selectDeck = { false },
            waitAfterSelection = { error("rejected selection must not wait") },
            startMatching = { startDispatches++ },
        )
        assertFalse(denied)
        assertEquals(0, startDispatches)

        val accepted = TournamentModeStrategy.dispatchDeckSelectionRecovery(
            freshStartProofReady = true,
            strategyId = "scheduled-wild",
            runMode = RunModeEnum.WILD,
            deckSlot = 1,
            selectDeck = {
                BetaScheduledDeckSelectionPermit.withPermit(context) {
                    val clicks = BetaScheduledDeckSelectionPermit.dispatchPageThenSlot(
                        clickPage = { action ->
                            selectorDispatches++
                            BetaScheduledDeckSelectionPermit.isValid(context.copy(action = action)) &&
                                StartupInputAuthorizationPolicy.allows(
                                    action, currentSessionReady = false, freshOnlineMenuReady = false,
                                    betaScheduledDeckSelectionPermitValid = true,
                                )
                        },
                        clickSlot = { action ->
                            selectorDispatches++
                            BetaScheduledDeckSelectionPermit.isValid(context.copy(action = action)) &&
                                StartupInputAuthorizationPolicy.allows(
                                    action, currentSessionReady = false, freshOnlineMenuReady = false,
                                    betaScheduledDeckSelectionPermitValid = true,
                                )
                        },
                    )
                    clicks.pageAccepted && clicks.slotAccepted
                } ?: false
            },
            waitAfterSelection = {},
            startMatching = { startDispatches++ },
        )
        assertTrue(accepted)
        assertEquals(2, selectorDispatches)
        assertEquals(1, startDispatches)
    }

    @Test
    fun `generic mode and start evidence cannot bypass the exact selection permit`() {
        val root = sourceRoot()
        val tournament = Files.readString(root.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "strategy", "mode",
            "TournamentModeStrategy.kt",
        )))
        val upstream = Files.readString(root.resolve(Path.of(
            "src", "main", "java", "club", "xiaojiawei", "hsscript", "status",
            "UpstreamScreenStateRecovery.kt",
        )))
        val start = tournament.substringAfter("fun startMatching() {")
            .substringBefore("private fun abortMatchmakingIfGameStarted")
        val permit = start.indexOf("DeckSelectionInputPermit.consume(")
        val genericModeProof = start.indexOf("isStartupScreenConfirmedForAction(\"matchmaking.start\")")
        val startClick = start.indexOf("clickMatchmakingStartControl()")

        assertTrue(permit >= 0)
        assertTrue(genericModeProof > permit)
        assertTrue(startClick > permit)
        assertTrue(
            start.substring(0, permit).contains("MandatoryRankSurrenderGuard.isTerminalCleanupPending()"),
        )
        assertTrue(
            start.substring(permit, genericModeProof).contains("reason=deck-selection-input-proof-missing"),
        )
        assertTrue(upstream.contains("TournamentModeStrategy.recoverDeckSelectionAndStart()"))
        assertFalse(upstream.contains("TournamentModeStrategy.startMatching()"))

        val cleanupBranch = start.substringAfter("if (MandatoryRankSurrenderGuard.isTerminalCleanupPending())")
            .substringBefore("val selectedStrategy")
        assertTrue(cleanupBranch.contains("DeckSelectionInputPermit.invalidate()"))
        assertTrue(start.contains("if (!permitAccepted)"))
    }

    private fun sourceRoot(): Path {
        val cwd = Path.of("").toAbsolutePath().normalize()
        return if (Files.exists(cwd.resolve(Path.of("src", "main", "java")))) {
            cwd
        } else {
            cwd.resolve("hs-script-app")
        }
    }
}
