package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptcardsdk.enums.CardActionEnum
import club.xiaojiawei.hsscriptcardsdk.enums.CardEffectTypeEnum

/**
 * Pure validation/model for card-group bridge operations. File IO stays
 * in the watcher through CardGroupUtil (the same store the settings UI
 * uses); this object only decides what a request may contain.
 */
object BetaControlCardGroups {
    const val MAX_CARDS_PER_GROUP = 500
    const val MAX_NAME_LENGTH = 64

    data class CardEntry(
        val cardId: String,
        val dbfId: Int = 0,
        val name: String = "",
        val effectType: String = CardEffectTypeEnum.UNKNOWN.name,
        val playActions: List<String> = listOf(CardActionEnum.NO_POINT.name),
        val powerActions: List<String> = emptyList(),
        val weight: Double = 1.0,
        val powerWeight: Double = 1.0,
        val changeWeight: Double = 0.0,
    )

    private val invalidNameChars = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    private val cardIdPattern = Regex("[A-Za-z0-9_-]{1,64}")

    /** Same rule as CardGroupUtil.isValidCardGroupName, plus bounds. */
    fun validGroupName(name: String): Boolean =
        name.isNotBlank() &&
            name.length <= MAX_NAME_LENGTH &&
            name == name.trim() &&
            name.none { it in invalidNameChars || it.isISOControl() } &&
            name != "." && name != ".."

    /** Returns a rejection reason, or null when every entry is valid. */
    fun validateCards(cards: List<CardEntry>): String? {
        if (cards.size > MAX_CARDS_PER_GROUP) return "card-group-too-many-cards"
        val seen = mutableSetOf<String>()
        for (card in cards) {
            if (!cardIdPattern.matches(card.cardId)) return "card-group-card-id-invalid"
            if (!seen.add(card.cardId)) return "card-group-card-duplicate"
            if (card.dbfId !in 0..10_000_000) return "card-group-dbf-id-out-of-range"
            if (card.name.length > 128 || card.name.any { it.isISOControl() }) {
                return "card-group-card-name-invalid"
            }
            if (CardEffectTypeEnum.entries.none { it.name == card.effectType }) {
                return "card-group-effect-type-invalid"
            }
            val actions = CardActionEnum.entries.map { it.name }.toSet()
            if (card.playActions.any { it !in actions } ||
                card.powerActions.any { it !in actions }
            ) {
                return "card-group-action-invalid"
            }
            for (weight in listOf(card.weight, card.powerWeight, card.changeWeight)) {
                if (!weight.isFinite() || weight < -100.0 || weight > 100.0) {
                    return "card-group-weight-out-of-range"
                }
            }
        }
        return null
    }
}
