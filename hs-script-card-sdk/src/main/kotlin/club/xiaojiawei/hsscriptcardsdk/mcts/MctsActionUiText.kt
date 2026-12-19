package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.Action
import club.xiaojiawei.hsscriptcardsdk.bean.AttackAction
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.PowerAction
import club.xiaojiawei.hsscriptcardsdk.bean.TurnOverAction
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum
import club.xiaojiawei.hsscriptcardsdk.util.CardDBUtil
import club.xiaojiawei.hsscriptcardsdk.util.CardIdentityCatalog
import java.util.concurrent.ConcurrentHashMap

/** Human-readable labels built from the actual selected action, never from action debug strings. */
object MctsActionUiText {
    private val internalToken = Regex("(?i)(?:[A-Z]{2,5}_?\\d{2,5}[A-Z0-9_]*|entity\\s*=?\\d+|cost\\s*=?\\d+)")
    private val databaseNameCache = ConcurrentHashMap<String, String>()

    fun describe(action: Action?): String? {
        action ?: return null
        if (action === TurnOverAction) return "结束回合"
        return when (action) {
            is PlayAction -> "出牌：${cardName(action)}"
            is AttackAction -> when {
                action.targetIsHero -> "攻击敌方英雄"
                action.creator?.cardType === CardTypeEnum.HERO -> "攻击"
                action.creator?.cardType === CardTypeEnum.MINION -> "攻击：${cardName(action)}"
                else -> "攻击"
            }
            is PowerAction -> "使用技能或地标"
            else -> "执行本回合动作"
        }
    }

    private fun cardName(action: Action): String {
        val card = action.creator ?: return "未识别卡牌"
        val entityName = card.entityName.trim().takeUnless { it.isEmpty() ||
            it.startsWith("UNKNOWN ENTITY", ignoreCase = true) || internalToken.containsMatchIn(it) }
        val databaseName = card.cardId.takeUnless(String::isBlank)?.let { cardId ->
            databaseNameCache.computeIfAbsent(cardId) {
                runCatching { CardDBUtil.queryCardById(cardId).firstOrNull()?.name?.trim() }
                    .getOrNull()
                    ?.takeUnless { it.isNullOrBlank() || it.startsWith("UNKNOWN", ignoreCase = true) || internalToken.containsMatchIn(it) }
                    .orEmpty()
            }.takeUnless(String::isBlank)
        }
        val catalogName = CardIdentityCatalog.lookup(card.cardId)?.name?.trim()?.takeUnless {
            it.isEmpty() || it.startsWith("UNKNOWN", ignoreCase = true) || internalToken.containsMatchIn(it)
        }
        return entityName ?: databaseName ?: catalogName ?: "未识别卡牌"
    }
}
