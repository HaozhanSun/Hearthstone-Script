package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.Action
import club.xiaojiawei.hsscriptcardsdk.bean.AttackAction
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.PowerAction
import club.xiaojiawei.hsscriptcardsdk.bean.TurnOverAction
import club.xiaojiawei.hsscriptcardsdk.util.CardIdentityCatalog

/** Human-readable labels built from the actual selected action, never from action debug strings. */
object MctsActionUiText {
    private val internalToken = Regex("(?i)(?:[A-Z]{2,5}_?\\d{2,5}[A-Z0-9_]*|entity\\s*=?\\d+|cost\\s*=?\\d+)")

    fun describe(action: Action?): String? {
        action ?: return null
        if (action === TurnOverAction) return "结束回合"
        return when (action) {
            is PlayAction -> "出牌：${cardName(action)}"
            is AttackAction -> if (action.targetIsHero) "攻击敌方英雄" else "攻击：${cardName(action)}"
            is PowerAction -> "使用技能或地标"
            else -> "执行本回合动作"
        }
    }

    private fun cardName(action: Action): String {
        val card = action.creator ?: return "未识别卡牌"
        val entityName = card.entityName.trim().takeUnless { it.isEmpty() ||
            it.startsWith("UNKNOWN ENTITY", ignoreCase = true) || internalToken.containsMatchIn(it) }
        val catalogName = CardIdentityCatalog.lookup(card.cardId)?.name?.trim()?.takeUnless {
            it.isEmpty() || it.startsWith("UNKNOWN", ignoreCase = true) || internalToken.containsMatchIn(it)
        }
        return entityName ?: catalogName ?: "未识别卡牌"
    }
}
