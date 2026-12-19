package club.xiaojiawei.hsscriptstrategysdk.deck

import club.xiaojiawei.hsscriptcardsdk.bean.AttackAction
import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptcardsdk.bean.InitAction
import club.xiaojiawei.hsscriptcardsdk.bean.MCTSArg
import club.xiaojiawei.hsscriptcardsdk.bean.Player
import club.xiaojiawei.hsscriptcardsdk.bean.TestCardAction
import club.xiaojiawei.hsscriptcardsdk.bean.War
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsDecisionModel
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsActionOrderPhase
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsTurnPhaseFence
import club.xiaojiawei.hsscriptcardsdk.mcts.MonteCarloTreeNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TemporarilyBlockedActionModelTest {
    @Test
    fun `suppressed entity does not veto another recognized copy attack in the MCTS root`() {
        val war = testWar()
        val prior = attacker("61").apply { isExhausted = true }
        val live = attacker("109").apply { isLaunchpad = true }
        val target = card("enemy-minion", "enemy-minion", CardTypeEnum.MINION)
        val rivalHero = card("enemy-hero", "enemy-hero", CardTypeEnum.HERO)
        war.addCard(prior, war.me.playArea)
        war.addCard(live, war.me.playArea)
        war.addCard(target, war.rival.playArea)
        war.addCard(rivalHero, war.rival.playArea)

        val delegate = object : MctsDecisionModel {
            override fun isActionLegal(action: club.xiaojiawei.hsscriptcardsdk.bean.Action, war: War) =
                action.creator?.isUncertain != true
        }
        val model = MCTSDeckStrategy.TemporarilyBlockedActionModel(
            delegate = delegate,
            blockedCreatorIds = setOf("61"),
            blockedCardIds = setOf("TLC_226"),
        )
        val node = root(war, model)
        val attacks = node.actions.filterIsInstance<AttackAction>()

        assertEquals(2, attacks.size, "the recognized attacker retains its minion and face choices")
        assertTrue(attacks.all { it.creator === live })
        assertEquals(setOf("enemy-minion", "enemy-hero"), attacks.map { it.targetEntityId }.toSet())
        assertFalse(live.isUncertain, "masking one entity must not mark its same-card copy uncertain")
        assertFalse(prior.isUncertain, "the blocked entity's original recognition must be restored")
        assertFalse(model.isActionLegal(AttackAction({}, {}, prior, targetEntityId = "enemy-minion"), war))
        assertTrue(node.actions.any { it === club.xiaojiawei.hsscriptcardsdk.bean.TurnOverAction })
    }

    @Test
    fun `delegate veto remains authoritative and exhausted attackers do not enter the root`() {
        val war = testWar()
        val exhausted = attacker("exhausted").apply { isExhausted = true; isLaunchpad = true }
        val live = attacker("live").apply { isLaunchpad = true }
        val rivalHero = card("enemy-hero", "enemy-hero", CardTypeEnum.HERO)
        war.addCard(exhausted, war.me.playArea)
        war.addCard(live, war.me.playArea)
        war.addCard(rivalHero, war.rival.playArea)

        val veto = object : MctsDecisionModel {
            override fun isActionLegal(action: club.xiaojiawei.hsscriptcardsdk.bean.Action, war: War) =
                action !is AttackAction || action.creator !== live
        }
        val node = root(war, MCTSDeckStrategy.TemporarilyBlockedActionModel(veto, emptySet(), emptySet()))

        assertTrue(node.actions.filterIsInstance<AttackAction>().isEmpty(), "delegate veto remains authoritative")
        assertFalse(node.actions.any { it is AttackAction && it.creator === exhausted })
    }

    @Test
    fun `attack generator enforces taunt target legality independently of entity suppression`() {
        val war = testWar()
        val live = attacker("109").apply { isLaunchpad = true }
        val taunt = card("taunt", "taunt", CardTypeEnum.MINION).apply { isTaunt = true }
        val other = card("other", "other", CardTypeEnum.MINION)
        val rivalHero = card("enemy-hero", "enemy-hero", CardTypeEnum.HERO)
        war.addCard(live, war.me.playArea)
        war.addCard(taunt, war.rival.playArea)
        war.addCard(other, war.rival.playArea)
        war.addCard(rivalHero, war.rival.playArea)

        val node = root(war, MCTSDeckStrategy.TemporarilyBlockedActionModel(
            delegate = object : MctsDecisionModel {
                override fun isActionLegal(action: club.xiaojiawei.hsscriptcardsdk.bean.Action, war: War) = true
            },
            blockedCreatorIds = emptySet(),
            blockedCardIds = emptySet(),
        ))
        val attacks = node.actions.filterIsInstance<AttackAction>()

        assertEquals(listOf("taunt"), attacks.map { it.targetEntityId })
    }

    @Test
    fun `exhausted minion cannot reenter MCTS root through suppressed-card fallback`() {
        val war = testWar()
        val exhausted = attacker("109").apply { isExhausted = true; isLaunchpad = true }
        val rivalHero = card("enemy-hero", "enemy-hero", CardTypeEnum.HERO)
        war.addCard(exhausted, war.me.playArea)
        war.addCard(rivalHero, war.rival.playArea)

        val node = root(war, MCTSDeckStrategy.TemporarilyBlockedActionModel(
            delegate = object : MctsDecisionModel {
                override fun isActionLegal(action: club.xiaojiawei.hsscriptcardsdk.bean.Action, war: War) = true
            },
            blockedCreatorIds = emptySet(),
            blockedCardIds = setOf("TLC_226"),
        ))
        assertTrue(node.actions.filterIsInstance<AttackAction>().isEmpty())
    }

    @Test
    fun `phase fence still vetoes an earlier attack phase after a later phase completed`() {
        val war = testWar()
        val live = attacker("109").apply { isLaunchpad = true }
        val rivalHero = card("enemy-hero", "enemy-hero", CardTypeEnum.HERO)
        war.addCard(live, war.me.playArea)
        war.addCard(rivalHero, war.rival.playArea)
        val fence = MctsTurnPhaseFence().apply { observe(MctsActionOrderPhase.HERO_ATTACK) }
        val delegate = object : MctsDecisionModel {
            override fun isActionLegal(action: club.xiaojiawei.hsscriptcardsdk.bean.Action, war: War) = true
            override fun actionOrderPhase(action: club.xiaojiawei.hsscriptcardsdk.bean.Action, war: War) =
                MctsActionOrderPhase.MINION_ATTACK
        }

        val node = root(war, MCTSDeckStrategy.TemporarilyBlockedActionModel(
            delegate = delegate,
            blockedCreatorIds = emptySet(),
            blockedCardIds = emptySet(),
            phaseFence = fence,
        ))
        assertTrue(node.actions.filterIsInstance<AttackAction>().isEmpty())
    }

    private fun root(war: War, model: MctsDecisionModel) = MonteCarloTreeNode(
        war,
        InitAction,
        MCTSArg(
            endMillisTime = Long.MAX_VALUE,
            turnCount = 1,
            turnFactor = 0.5,
            countPerTurn = 1,
            scoreCalculator = { 0.0 },
            enableMultiThread = false,
            decisionModel = model,
        ),
    )

    private fun testWar(): War {
        val war = War()
        val me = Player(playerId = "me", gameId = "local", war = war)
        val rival = Player(playerId = "rival", gameId = "remote", war = war)
        war.me = me
        war.rival = rival
        war.player1 = me
        war.player2 = rival
        war.currentPlayer = me
        war.isMyTurn = true
        me.turn = 9
        return war
    }

    private fun attacker(entityId: String) = card(entityId, "TLC_226", CardTypeEnum.MINION).apply {
        atc = 3
        health = 3
        isExhausted = false
        action.belongCard = this
    }

    private fun card(entityId: String, cardId: String, type: CardTypeEnum) = Card(TestCardAction()).apply {
        this.entityId = entityId
        this.cardId = cardId
        cardType = type
        atc = 1
        health = 3
        action.belongCard = this
    }
}
