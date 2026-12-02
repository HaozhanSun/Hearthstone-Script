package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.AttackAction
import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.TestCardAction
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
    fun `attacks name the target or visible minion without engine details`() {
        val minion = Card(TestCardAction()).apply { cardId = "GVG_075"; entityId = "77"; entityName = "船载火炮" }
        val heroAttack = AttackAction({}, {}, minion, targetIsHero = true)
        val minionAttack = AttackAction({}, {}, minion, targetEntityId = "88", targetIsHero = false)

        assertEquals("攻击敌方英雄", MctsActionUiText.describe(heroAttack))
        val text = MctsActionUiText.describe(minionAttack).orEmpty()
        assertEquals("攻击：船载火炮", text)
        assertFalse(text.contains("GVG_075"))
        assertFalse(text.contains("88"))
    }
}
