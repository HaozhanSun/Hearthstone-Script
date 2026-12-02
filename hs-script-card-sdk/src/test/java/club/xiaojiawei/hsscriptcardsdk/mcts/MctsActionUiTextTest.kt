package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.AttackAction
import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.TestCardAction
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum
import club.xiaojiawei.hsscriptcardsdk.util.CardDBUtil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class MctsActionUiTextTest {
    @Test
    fun `card play uses visible name and unknown card never exposes identifiers`() {
        val named = Card(TestCardAction()).apply { cardId = "TOY_518"; entityId = "4201"; entityName = "宝藏经销商" }
        val unknown = Card(TestCardAction()).apply { cardId = "NEW_999"; entityId = "9912"; entityName = "UNKNOWN ENTITY 9912" }

        assertEquals("出牌：宝藏经销商", MctsActionUiText.describe(PlayAction({}, {}, named)))
        val safeUnknown = MctsActionUiText.describe(PlayAction({}, {}, unknown)).orEmpty()
        assertEquals("出牌：未识别卡牌", safeUnknown)
        assertFalse(safeUnknown.contains("NEW_999"))
        assertFalse(safeUnknown.contains("9912"))
    }

    @Test
    fun `id-only card uses its local database name in the selected action line`() {
        val databaseName = CardDBUtil.queryCardById("SW_028").firstOrNull()?.name
        assertEquals("开进码头", databaseName)
        val idOnlyQuest = Card(TestCardAction()).apply {
            cardId = "SW_028"
            entityId = "71"
            entityName = "UNKNOWN ENTITY [cardType=INVALID]"
        }

        val line = MctsActionUiText.describe(PlayAction({}, {}, idOnlyQuest)).orEmpty()

        assertEquals("出牌：开进码头", line)
        assertFalse(line.contains("SW_028"))
        assertFalse(line.contains("71"))
        assertFalse(line.contains("cost", ignoreCase = true))
        assertFalse(line.contains("entity", ignoreCase = true))
        assertFalse(line.contains("GLOBAL_TURN_PLAN"))
    }

    @Test
    fun `attacks name the target or visible minion without engine details`() {
        val minion = Card(TestCardAction()).apply { cardId = "GVG_075"; entityId = "77"; entityName = "船载火炮"; cardType = CardTypeEnum.MINION }
        val heroAttack = AttackAction({}, {}, minion, targetIsHero = true)
        val minionAttack = AttackAction({}, {}, minion, targetEntityId = "88", targetIsHero = false)

        assertEquals("攻击敌方英雄", MctsActionUiText.describe(heroAttack))
        val text = MctsActionUiText.describe(minionAttack).orEmpty()
        assertEquals("攻击：船载火炮", text)
        assertFalse(text.contains("GVG_075"))
        assertFalse(text.contains("88"))
    }

    @Test
    fun `hero attacks never expose the hero name`() {
        val hero = Card(TestCardAction()).apply {
            cardId = "HERO_01"
            entityId = "hero-entity-73"
            entityName = "征服者安海尔德"
            cardType = CardTypeEnum.HERO
        }

        val attackMinion = AttackAction({}, {}, hero, targetEntityId = "enemy-minion-9", targetIsHero = false)
        val attackHero = AttackAction({}, {}, hero, targetEntityId = "enemy-hero-2", targetIsHero = true)

        assertEquals("攻击", MctsActionUiText.describe(attackMinion))
        assertEquals("攻击敌方英雄", MctsActionUiText.describe(attackHero))
        assertFalse(MctsActionUiText.describe(attackMinion).orEmpty().contains("征服者安海尔德"))
        assertFalse(MctsActionUiText.describe(attackMinion).orEmpty().contains("HERO_01"))
        assertFalse(MctsActionUiText.describe(attackMinion).orEmpty().contains("hero-entity-73"))
    }
}
