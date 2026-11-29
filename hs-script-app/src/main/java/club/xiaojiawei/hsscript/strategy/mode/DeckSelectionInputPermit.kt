package club.xiaojiawei.hsscript.strategy.mode

import java.util.concurrent.atomic.AtomicReference

/**
 * One-use, exact-client proof that the configured deck selection transaction
 * reached the input consumer before Start was considered.  It is not a deck
 * class proof; the client currently exposes no reliable pre-queue slot
 * identity, so that prerequisite remains documented separately.
 */
internal object DeckSelectionInputPermit {
    private data class Permit(
        val strategyId: String,
        val deckSlot: Int,
        val pid: Int,
        val hwnd: String,
        val issuedAt: Long,
    )

    const val MAX_AGE_MS = 30_000L
    private val current = AtomicReference<Permit?>(null)

    fun issue(
        strategyId: String,
        deckSlot: Int,
        pid: Int?,
        hwnd: String?,
        exactWindowVerified: Boolean,
        now: Long,
    ): Boolean {
        if (strategyId.isBlank() || deckSlot !in 1..9 || pid == null || pid <= 0 ||
            hwnd.isNullOrBlank() || !exactWindowVerified
        ) {
            current.set(null)
            return false
        }
        current.set(Permit(strategyId, deckSlot, pid, hwnd, now))
        return true
    }

    fun isValid(
        strategyId: String,
        deckSlot: Int,
        pid: Int?,
        hwnd: String?,
        now: Long,
    ): Boolean = current.get()?.let {
        it.strategyId == strategyId && it.deckSlot == deckSlot && it.pid == pid && it.hwnd == hwnd &&
            now >= it.issuedAt && now - it.issuedAt <= MAX_AGE_MS
    } == true

    fun consume(
        strategyId: String,
        deckSlot: Int,
        pid: Int?,
        hwnd: String?,
        now: Long,
    ): Boolean {
        val permit = current.get() ?: return false
        if (permit.strategyId != strategyId || permit.deckSlot != deckSlot || permit.pid != pid ||
            permit.hwnd != hwnd || now < permit.issuedAt || now - permit.issuedAt > MAX_AGE_MS
        ) return false
        return current.compareAndSet(permit, null)
    }

    /**
     * Invalidate a selection transaction before starting a replacement or
     * abandoning Start for a safety veto.  A later direct Start must never
     * reuse an older same-client permit.
     */
    fun invalidate() {
        current.set(null)
    }

    internal fun resetForTest() {
        invalidate()
    }
}
