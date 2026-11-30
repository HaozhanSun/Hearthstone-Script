package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptcardsdk.bean.MCTSArg
import club.xiaojiawei.hsscriptcardsdk.bean.Player
import club.xiaojiawei.hsscriptcardsdk.bean.TestCardAction
import club.xiaojiawei.hsscriptcardsdk.bean.War
import club.xiaojiawei.hsscriptbase.enums.WarPhaseEnum
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum
import java.nio.file.Files
import java.util.function.Function
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MctsRootDecisionTelemetryTest {
    @Test
    fun `root summary distinguishes identified generated and blocked own-hand cards and correlates selected dispatch outcome`() {
        val rootDir = Files.createTempDirectory("mcts-root-decision-").toFile()
        val oldRoot = System.getProperty("hs.script.mcts-replay.dir")
        System.setProperty("hs.script.mcts-replay.dir", rootDir.absolutePath)
        try {
            val war = testWar()
            war.me.resources = 2
            war.me.turn = 4
            war.startTime = 987654L
            val playable = minion("TEST_PLAYABLE", "Known Test Minion", "playable", 1)
            val playableSecond = minion("TEST_PLAYABLE_2", "Second Test Minion", "playable-2", 1)
            val opaque = Card(TestCardAction()).apply {
                cardId = "TEST_OPAQUE"
                entityName = "Opaque Test Spell"
                entityId = "opaque"
                cost = 1
                cardType = CardTypeEnum.SPELL
            }
            val unaffordable = minion("TEST_COSTLY", "Costly Test Minion", "costly", 3)
            val uncertain = minion("", "UNKNOWN ENTITY", "uncertain", 1).apply { isUncertain = true }
            war.addCard(playable, war.me.handArea)
            war.addCard(playableSecond, war.me.handArea)
            war.addCard(opaque, war.me.handArea)
            war.addCard(unaffordable, war.me.handArea)
            war.addCard(uncertain, war.me.handArea)

            val arg = MCTSArg(
                endMillisTime = System.currentTimeMillis() + 2_500L,
                turnCount = 1,
                turnFactor = 0.5,
                countPerTurn = 100,
                scoreCalculator = Function { 0.0 },
                enableMultiThread = false,
                debugName = "telemetry-test",
                decisionModel = object : MctsDecisionModel {
                    override fun canCreateOpaqueAction(card: Card, war: War): Boolean = card.cardId == "TEST_OPAQUE"
                },
                experimentalSearch = true,
                experimentalActionBudgetMillis = 2_500L,
            )
            val result = MonteCarloTreeSearch().searchBestNode(war, arg)
            assertTrue(result.isNotEmpty())

            val replay = rootDir.walkTopDown().first { it.name == "decisions.jsonl" }.readLines()
            val summary = replay.first { it.contains("\"event\":\"root_decision_summary\"") }
            assertTrue(summary.contains("\"decisionId\":"))
            assertTrue(summary.contains("\"cardId\":\"TEST_PLAYABLE\""))
            assertTrue(summary.contains("\"recognition\":\"IDENTIFIED\""))
            assertTrue(summary.contains("\"route\":\"PARSED\""))
            assertTrue(summary.contains("\"route\":\"OPAQUE_FALLBACK\""))
            assertTrue(summary.contains("\"cardId\":\"TEST_COSTLY\""))
            assertTrue(summary.contains("\"reason\":\"insufficient-mana\""))
            assertTrue(summary.contains("\"recognition\":\"UNCERTAIN\""))
            assertTrue(summary.contains("\"candidateState\":\"SELECTED\""))
            assertTrue(summary.contains("LEGAL_SCORED_NOT_SELECTED"))
            assertTrue(summary.contains("\"liveOwnHand\":"))
            assertTrue(summary.contains("\"searchRootOwnHand\":"))
            assertTrue(summary.contains("search-root-copy-changed-card-uncertainty"))
            assertFalse(summary.contains("\"opponentHand\""))

            val decisionId = Regex("\\\"decisionId\\\":\\\"([^\\\"]+)\\\"")
                .find(summary)?.groupValues?.get(1)
            assertTrue(!decisionId.isNullOrBlank())
            val selected = replay.first { it.contains("\"event\":\"search_selected\"") }
            assertTrue(selected.contains("\"decisionId\":\"$decisionId\""))

            val action = result.first()
            val dispatch = MctsReplayTrace.actionOutcomeDetails(action, "DISPATCHED")
            val confirmed = MctsReplayTrace.actionOutcomeDetails(action, "CONFIRMED")
            val unconfirmed = MctsReplayTrace.actionOutcomeDetails(action, "UNCONFIRMED")
            assertEquals(dispatch["decisionId"], confirmed["decisionId"])
            assertEquals(dispatch["decisionId"], unconfirmed["decisionId"])
            assertEquals("DISPATCHED", dispatch["outcome"])
            assertEquals("CONFIRMED", confirmed["outcome"])
            assertEquals("UNCONFIRMED", unconfirmed["outcome"])
            MctsReplayTrace.record(
                war,
                "action_dispatched",
                "selected test action dispatch",
                dispatch + mapOf("stateBefore" to "ownHand=2"),
                rootDir,
            )
            MctsReplayTrace.record(
                war,
                "action_confirmed",
                "selected test action confirmed",
                confirmed + mapOf("stateBefore" to "ownHand=2", "stateAfter" to "ownHand=1"),
                rootDir,
            )
            MctsReplayTrace.record(
                war,
                "action_unconfirmed",
                "selected test action remains unconfirmed",
                unconfirmed + mapOf("stateBefore" to "ownHand=2", "stateAfter" to "ownHand=2"),
                rootDir,
            )
            val outcomes = rootDir.walkTopDown().first { it.name == "decisions.jsonl" }.readLines()
                .filter { it.contains("\"event\":\"action_dispatched\"") ||
                    it.contains("\"event\":\"action_confirmed\"") ||
                    it.contains("\"event\":\"action_unconfirmed\"") }
            assertEquals(3, outcomes.size)
            assertTrue(outcomes.all { it.contains("\"decisionId\":\"${dispatch["decisionId"]}\"") })
            assertTrue(outcomes.any { it.contains("\"stateAfter\":\"ownHand=1\"") })
            assertTrue(outcomes.any { it.contains("\"stateAfter\":\"ownHand=2\"") })
        } finally {
            if (oldRoot == null) System.clearProperty("hs.script.mcts-replay.dir")
            else System.setProperty("hs.script.mcts-replay.dir", oldRoot)
            rootDir.deleteRecursively()
        }
    }

    private fun testWar(): War {
        val war = War()
        val me = Player(playerId = "me", war = war)
        val rival = Player(playerId = "rival", war = war)
        war.me = me
        war.rival = rival
        war.player1 = me
        war.player2 = rival
        war.currentPlayer = me
        war.isMyTurn = true
        war.currentPhase = WarPhaseEnum.GAME_TURN
        val myHero = Card(TestCardAction()).apply {
            entityId = "my-hero"
            cardId = "HERO_TEST"
            cardType = CardTypeEnum.HERO
            health = 30
        }
        val rivalHero = Card(TestCardAction()).apply {
            entityId = "rival-hero"
            cardId = "RIVAL_HERO_TEST"
            cardType = CardTypeEnum.HERO
            health = 30
        }
        war.addCard(myHero, me.playArea)
        war.addCard(rivalHero, rival.playArea)
        return war
    }

    private fun minion(cardId: String, name: String, entityId: String, cost: Int) =
        Card(TestCardAction()).apply {
            this.cardId = cardId
            entityName = name
            this.entityId = entityId
            this.cost = cost
            cardType = CardTypeEnum.MINION
            health = 2
        }
}
