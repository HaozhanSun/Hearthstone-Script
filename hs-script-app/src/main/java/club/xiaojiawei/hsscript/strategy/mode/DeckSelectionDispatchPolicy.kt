package club.xiaojiawei.hsscript.strategy.mode

/**
 * The deck-page and explicit-slot clicks are one transaction.  A log line
 * saying which slot was intended is not evidence that Windows accepted the
 * input; a terminal-cleanup or focus gate can reject either click.  Queue
 * start is permitted only after both dispatches were accepted.
 */
internal object DeckSelectionDispatchPolicy {
    enum class Decision {
        ALLOW_START,
        BLOCK_DECK_PAGE_INPUT,
        BLOCK_DECK_SLOT_INPUT,
    }

    fun decide(deckPageAccepted: Boolean, deckSlotAccepted: Boolean): Decision = when {
        !deckPageAccepted -> Decision.BLOCK_DECK_PAGE_INPUT
        !deckSlotAccepted -> Decision.BLOCK_DECK_SLOT_INPUT
        else -> Decision.ALLOW_START
    }

    fun allowsStart(deckPageAccepted: Boolean, deckSlotAccepted: Boolean): Boolean =
        decide(deckPageAccepted, deckSlotAccepted) == Decision.ALLOW_START
}
