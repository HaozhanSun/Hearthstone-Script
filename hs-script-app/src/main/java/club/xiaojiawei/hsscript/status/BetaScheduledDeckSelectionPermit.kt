package club.xiaojiawei.hsscript.status

import java.util.concurrent.atomic.AtomicReference

/**
 * One scheduled Beta WILD/CASUAL startup may select its configured deck before
 * Power.log creates a session. This capability never authorizes matchmaking.start.
 */
internal object BetaScheduledDeckSelectionPermit {
    const val PAGE_ACTION = "matchmaking.scheduled.select-deck-page"
    const val SLOT_ACTION = "matchmaking.scheduled.select-deck-slot"
    const val MAX_AGE_MS = 8_000L

    internal fun isSelectionAction(action: String): Boolean = action == PAGE_ACTION || action == SLOT_ACTION

    data class Context(
        val action: String,
        val betaChannel: Boolean,
        val strategyId: String?,
        val configuredMode: String?,
        val deckSlot: Int,
        val expectedDeckSlot: Int,
        val pid: Int?,
        val hwnd: String?,
        val exactWindowVerified: Boolean,
        val freshForegroundSelector: Boolean,
        val paused: Boolean,
        val working: Boolean,
        val currentSessionReady: Boolean,
        val freshOnlineMenuReady: Boolean,
        val activeGame: Boolean,
        val activeMatchmaking: Boolean,
        val terminal: Boolean,
        val rankBarrierPending: Boolean,
        val nowEpochMs: Long,
    )

    private data class Permit(
        val strategyId: String,
        val runMode: String,
        val deckSlot: Int,
        val pid: Int,
        val hwnd: String,
        val issuedAtEpochMs: Long,
    ) {
        @Volatile var phase: Phase = Phase.DECK_PAGE
    }

    private enum class Phase { DECK_PAGE, DECK_SLOT, COMPLETE }
    private val current = AtomicReference<Permit?>(null)

    internal fun isActive(): Boolean = current.get() != null

    internal fun hasAcceptedDeckPageClick(): Boolean =
        current.get()?.phase?.let { it != Phase.DECK_PAGE } == true

    internal fun markDeckPageAccepted() {
        current.get()?.let { permit ->
            check(permit.phase == Phase.DECK_PAGE) { "scheduled-deck-page-phase-mismatch" }
            permit.phase = Phase.DECK_SLOT
        }
    }

    internal fun markDeckSlotAccepted() {
        current.get()?.let { permit ->
            check(permit.phase == Phase.DECK_SLOT) { "scheduled-deck-slot-phase-mismatch" }
            permit.phase = Phase.COMPLETE
        }
    }

    internal data class ClickSequenceResult(val pageAccepted: Boolean, val slotAccepted: Boolean)

    internal fun dispatchPageThenSlot(
        clickPage: (String) -> Boolean,
        clickSlot: (String) -> Boolean,
    ): ClickSequenceResult {
        val permit = current.get() ?: return ClickSequenceResult(false, false)
        if (permit.phase != Phase.DECK_PAGE) return ClickSequenceResult(false, false)
        if (!clickPage(PAGE_ACTION)) return ClickSequenceResult(false, false)
        markDeckPageAccepted()
        val slotAccepted = clickSlot(SLOT_ACTION)
        if (slotAccepted) markDeckSlotAccepted()
        return ClickSequenceResult(true, slotAccepted)
    }

    fun <T> withPermit(context: Context, block: () -> T): T? {
        if (!isIssuable(context)) return null
        val permit = Permit(
            strategyId = context.strategyId!!,
            runMode = context.configuredMode!!,
            deckSlot = context.deckSlot,
            pid = context.pid!!,
            hwnd = context.hwnd!!,
            issuedAtEpochMs = context.nowEpochMs,
        )
        if (!current.compareAndSet(null, permit)) return null
        return try {
            block()
        } finally {
            current.compareAndSet(permit, null)
        }
    }

    fun isValid(context: Context): Boolean {
        val permit = current.get() ?: return false
        val phaseMatches = when (permit.phase) {
            Phase.DECK_PAGE -> context.action == PAGE_ACTION
            Phase.DECK_SLOT -> context.action == SLOT_ACTION
            Phase.COMPLETE -> false
        }
        return phaseMatches && isBoundAndSafe(context, permit)
    }

    private fun isIssuable(context: Context): Boolean =
        context.action == PAGE_ACTION && isBoundAndSafe(context, permit = null)

    private fun isBoundAndSafe(context: Context, permit: Permit?): Boolean {
        val strategyId = permit?.strategyId ?: context.strategyId
        val runMode = permit?.runMode ?: context.configuredMode
        val deckSlot = permit?.deckSlot ?: context.deckSlot
        val pid = permit?.pid ?: context.pid
        val hwnd = permit?.hwnd ?: context.hwnd
        val issuedAt = permit?.issuedAtEpochMs ?: context.nowEpochMs
        return context.betaChannel && runMode in setOf("WILD", "CASUAL") &&
            !strategyId.isNullOrBlank() && context.strategyId == strategyId && context.configuredMode == runMode &&
            deckSlot in 1..9 && context.deckSlot == deckSlot && context.expectedDeckSlot == deckSlot &&
            pid != null && pid > 0 && context.pid == pid && !hwnd.isNullOrBlank() && context.hwnd == hwnd &&
            context.exactWindowVerified && context.freshForegroundSelector &&
            !context.paused && context.working && !context.currentSessionReady && !context.freshOnlineMenuReady &&
            !context.activeGame && !context.activeMatchmaking && !context.terminal && !context.rankBarrierPending &&
            context.nowEpochMs >= issuedAt && context.nowEpochMs - issuedAt <= MAX_AGE_MS
    }

    internal fun resetForTest() = current.set(null)
}
