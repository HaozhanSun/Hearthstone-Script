package club.xiaojiawei.hsscript.listener.log

import club.xiaojiawei.hsscriptcardsdk.mcts.MctsReplayTrace
import club.xiaojiawei.hsscript.utils.PowerLogUtil
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PowerActionEvidenceMctsReconciliationTest {

    @Test
    fun `fresh accepted attack blocks reconcile the recorded game 2 3 and CAP_104 game 4 cases`() {
        // Entity/card pairs are taken from the action_unconfirmed replay rows.
        val cases = listOf(
            "game2-core-nx2-028" to ("27" to "CORE_NX2_028"),
            "game2-cap-107t" to ("160" to "CAP_107t"),
            "game2-cap-104" to ("34" to "CAP_104"),
            "game3-cfm-637" to ("23" to "CFM_637"),
            "game3-sw-029" to ("20" to "SW_029"),
            "game4-cap-104" to ("48" to "CAP_104"),
        )
        MctsReplayTrace.installActionConfirmationProbe(PowerActionEvidence::actionConfirmedRecently)

        cases.forEachIndexed { index, (label, identity) ->
            val (entityId, cardId) = identity
            val dispatchStartedAt = System.currentTimeMillis() - 100L - index * 2L
            assertFalse(
                MctsReplayTrace.hasAuthoritativeActionConfirmation(entityId, "ATTACK", dispatchStartedAt),
                "$label must remain unresolved until a post-dispatch authoritative block arrives",
            )

            PowerLogUtil.isRelevance(
                "D 21:19:51.0020000 PowerTaskList.DebugPrintPower() - BLOCK_START BlockType=ATTACK " +
                    "Entity=[entityName=test-minion id=$entityId zone=PLAY zonePos=1 cardId=$cardId player=1]",
            )

            assertTrue(
                MctsReplayTrace.hasAuthoritativeActionConfirmation(entityId, "ATTACK", dispatchStartedAt),
                "$label should reconcile from its exact entity's accepted Power.log ATTACK block",
            )
            assertFalse(
                MctsReplayTrace.hasAuthoritativeActionConfirmation("unrelated-$entityId", "ATTACK", dispatchStartedAt),
                "$label must not confirm an unrelated creator",
            )
            assertFalse(
                MctsReplayTrace.hasAuthoritativeActionConfirmation(entityId, "PLAY", dispatchStartedAt),
                "$label attack evidence must not confirm a different action type",
            )
        }
    }

    @Test
    fun `older replayed attack evidence cannot confirm a new dispatch`() {
        val entityId = "late-replay-test-${System.nanoTime()}"
        PowerLogUtil.isRelevance(
            "D 21:19:51.0020000 PowerTaskList.DebugPrintPower() - BLOCK_START BlockType=ATTACK " +
                "Entity=[entityName=test-minion id=$entityId zone=PLAY zonePos=1 cardId=CAP_104 player=1]",
        )
        MctsReplayTrace.installActionConfirmationProbe(PowerActionEvidence::actionConfirmedRecently)

        assertFalse(
            MctsReplayTrace.hasAuthoritativeActionConfirmation(entityId, "ATTACK", System.currentTimeMillis() + 50L),
            "an old/replayed block before the dispatch timestamp must remain unknown",
        )
        assertFalse(
            MctsReplayTrace.hasAuthoritativeActionConfirmation(entityId, "ATTACK", System.currentTimeMillis() + 100L),
            "evidence older than the dispatch timestamp must remain unknown",
        )
    }
}
