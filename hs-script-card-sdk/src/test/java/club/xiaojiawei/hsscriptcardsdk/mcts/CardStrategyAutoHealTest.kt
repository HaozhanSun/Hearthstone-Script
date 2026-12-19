package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.DBCard
import club.xiaojiawei.hsscriptcardsdk.cardparser.ParsedCardActionFactory
import club.xiaojiawei.hsscriptcardsdk.util.CardIdentityCatalog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression tests for the Dec 18, 2026 card-strategy auto-heal.
 * Log classes: IDENTITY_FILTERED 713 (all name-resolved), FILTERED_PLAY 99,
 * CARD_ACTION_PARSER_UNAVAILABLE 52, MCTS_LIVE_ROOT_ACTION_MISMATCH 433.
 */
class CardStrategyAutoHealTest {

    @Test
    fun `resolved identity heals ID-only unknown entity name`() {
        val warnings = MctsOperatorDiagnostics.fromRootScan(
            listOf(
                mapOf(
                    "kind" to "HAND_CARD", "cardId" to "BAR_844", "entityId" to "e1",
                    "name" to "前锋战斧", "identityName" to "前锋战斧",
                    "recognition" to "ID_ONLY", "snapshotStatus" to "UNKNOWN_ENTITY_NAME",
                ),
            ),
        )
        assertTrue(warnings.isEmpty(), "resolved name+cardId must not warn: $warnings")
    }

    @Test
    fun `unresolved identity still warns`() {
        val warnings = MctsOperatorDiagnostics.fromRootScan(
            listOf(
                mapOf(
                    "kind" to "HAND_CARD", "cardId" to "ZZZ_999", "entityId" to "e2",
                    "name" to "未识别卡牌", "recognition" to "ID_ONLY",
                    "snapshotStatus" to "UNKNOWN_ENTITY_NAME",
                ),
                mapOf(
                    "kind" to "HAND_CARD", "cardId" to "", "entityId" to "e3",
                    "name" to "未知卡牌", "recognition" to "UNKNOWN_CARD_ID",
                    "snapshotStatus" to "MISSING_CARD_ID",
                ),
                mapOf(
                    "kind" to "HAND_CARD", "cardId" to "BAR_844", "entityId" to "e4",
                    "name" to "前锋战斧", "recognition" to "ID_ONLY",
                    "snapshotStatus" to "INVALID_CARD_TYPE",
                ),
            ),
        )
        assertEquals(3, warnings.size)
        assertTrue(warnings.all { it.identityIncomplete })
    }

    @Test
    fun `catalog heals db-missing identity without granting action`() {
        assertEquals("同化软泥怪", CardIdentityCatalog.lookup("BE_734")?.name)
        assertEquals("奇利亚斯豪华版3000型", CardIdentityCatalog.lookup("TOY_330t12")?.name)
        ParsedCardActionFactory.clear()
        assertNull(ParsedCardActionFactory.getOrCreate("BE_734", "同化软泥怪"))
        ParsedCardActionFactory.clear()
    }

    @Test
    fun `no-target minion and spell get opaque auto-heal fallback`() {
        val minion = DBCard(
            cardId = "GDB_303", name = "爆炎流星", attack = 3, health = 4, cost = 3,
            text = "<b>战吼：</b>随机将5张火焰法术牌洗入你的牌库", type = "MINION",
        )
        assertEquals("AUTOHEAL_OPAQUE_MINION", ParsedCardActionFactory.autoHealRoute(minion))
        ParsedCardActionFactory.clear()
        assertNotNull(ParsedCardActionFactory.getOrCreate(minion))
        ParsedCardActionFactory.clear()

        val spell = DBCard(
            cardId = "SCH_235", name = "衰变飞弹", cost = 1,
            text = "随机向敌方随从发射三枚飞弹", type = "SPELL",
        )
        assertEquals("AUTOHEAL_OPAQUE_SPELL", ParsedCardActionFactory.autoHealRoute(spell))
    }

    @Test
    fun `target choice discover and cast-when-drawn stay fail-closed`() {
        fun route(text: String, type: String = "MINION") = ParsedCardActionFactory.autoHealRoute(
            DBCard(cardId = "T_1", name = "测试", attack = 3, health = 3, cost = 3, text = text, type = type),
        )
        assertNull(route("<b>战吼：</b>从你对手的牌库中<b>发现</b>一张牌")) // BAR_081
        assertNull(route("<b>战吼：</b>选择一张神奇宝藏")) // VAC_702
        assertNull(route("<b>战吼：</b>消灭一个具有嘲讽的敌方随从")) // EX1_002
        assertNull(route("<b>战吼：</b>如果你的手牌中有暗影法术牌，则造成2点伤害")) // DED_513
        assertNull(route("<b>抽到时施放</b> 获得2点护甲值", "SPELL")) // JAIL_386t
        assertNull(route("<b>奥秘：</b>在你的对手使用一张随从牌后", "SPELL")) // CFM_620
        assertNull(route("", "SPELL"))
        assertNull(
            ParsedCardActionFactory.autoHealRoute(
                DBCard(cardId = "T_2", name = "无属性", attack = null, health = null, text = "", type = "MINION"),
            ),
        )
    }

    @Test
    fun `deduper counts emitted and suppressed repeats`() {
        val deduper = MctsOperatorWarningDeduper()
        val warning = MctsOperatorWarning(
            cardKey = "e1", cardId = "ZZZ_999", entityId = "e1",
            cardName = "未识别卡牌", identityIncomplete = true,
            reasonCodes = listOf("ID_ONLY"),
        )
        assertTrue(deduper.shouldEmit("g1", warning))
        assertFalse(deduper.shouldEmit("g1", warning))
        assertFalse(deduper.shouldEmit("g1", warning))
        assertEquals(1L, deduper.emittedCount)
        assertEquals(2L, deduper.suppressedCount)
    }
}
