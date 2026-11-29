package club.xiaojiawei.hsscript.strategy.mode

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

        assertTrue(tournament.contains("if (!selectDeck(deckStrategy, expectedDeckSlot))"))
        assertTrue(tournament.contains("if (!selectDeck(deckStrategy, slot))"))
        assertTrue(
            tournament.indexOf("if (!selectDeck(deckStrategy, slot))") <
                tournament.indexOf("fun startMatching() {"),
        )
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
