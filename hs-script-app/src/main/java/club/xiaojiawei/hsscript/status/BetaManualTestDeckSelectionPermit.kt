package club.xiaojiawei.hsscript.status

import java.util.concurrent.atomic.AtomicReference

/**
 * Narrow, synchronous authorization for the two deck-selection clicks made by
 * an explicitly reserved Beta manual test. It cannot authorize matchmaking.start.
 */
internal object BetaManualTestDeckSelectionPermit {
    const val PAGE_ACTION = "matchmaking.manual-test.select-deck-page"
    const val SLOT_ACTION = "matchmaking.manual-test.select-deck-slot"
    const val MAX_AGE_MS = 8_000L

    internal fun isSelectionAction(action: String): Boolean = action == PAGE_ACTION || action == SLOT_ACTION

    data class Lease(
        val requestId: String,
        val strategyId: String,
        val runMode: String,
        val expiresAtEpochMs: Long,
        val startReserved: Boolean,
    )

    data class Context(
        val action: String,
        val betaChannel: Boolean,
        val permitRequestId: String?,
        val activeLease: Lease?,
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
        val inWar: Boolean,
        val activeMatchmaking: Boolean,
        val terminal: Boolean,
        val rankBarrierPending: Boolean,
        val nowEpochMs: Long,
        val issuedAtEpochMs: Long,
        /** Exact, fresh post-result configured-mode deck/Start proof. */
        val postResultRecoveryProof: Boolean = false,
    )

    private data class Permit(
        val requestId: String,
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

    // MouseUtil performs final E2E authorization on a long-lived input worker,
    // so a ThreadLocal permit disappears before the native click is sent.
    // Keep only this short, single-transaction permit visible process-wide;
    // every dispatch still revalidates its exact action phase and live fences.
    private val current = AtomicReference<Permit?>(null)

    internal fun currentRequestId(): String? = current.get()?.requestId
    internal fun currentIssuedAtEpochMs(): Long? = current.get()?.issuedAtEpochMs
    internal fun currentDeckSlot(): Int? = current.get()?.deckSlot
    internal fun hasAcceptedDeckPageClick(): Boolean =
        current.get()?.phase?.let { it != Phase.DECK_PAGE } == true
    internal fun markDeckPageAccepted() {
        current.get()?.let { permit ->
            check(permit.phase == Phase.DECK_PAGE) { "manual-test-deck-page-phase-mismatch" }
            permit.phase = Phase.DECK_SLOT
        }
    }
    internal fun markDeckSlotAccepted() {
        current.get()?.let { permit ->
            check(permit.phase == Phase.DECK_SLOT) { "manual-test-deck-slot-phase-mismatch" }
            permit.phase = Phase.COMPLETE
        }
    }

    internal data class ClickSequenceResult(val pageAccepted: Boolean, val slotAccepted: Boolean)

    /** Production selector and consumer tests share this strictly ordered two-click transaction. */
    internal fun dispatchPageThenSlot(
        clickPage: (String) -> Boolean,
        clickSlot: (String) -> Boolean,
    ): ClickSequenceResult {
        val permit = current.get() ?: return ClickSequenceResult(false, false)
        if (permit.phase != Phase.DECK_PAGE) return ClickSequenceResult(false, false)
        val pageAccepted = clickPage(PAGE_ACTION)
        if (!pageAccepted) return ClickSequenceResult(false, false)
        markDeckPageAccepted()
        val slotAccepted = clickSlot(SLOT_ACTION)
        if (slotAccepted) markDeckSlotAccepted()
        return ClickSequenceResult(true, slotAccepted)
    }

    fun <T> withPermit(
        requestId: String,
        strategyId: String,
        runMode: String,
        deckSlot: Int,
        pid: Int,
        hwnd: String,
        nowEpochMs: Long,
        block: () -> T,
    ): T {
        require(requestId.isNotBlank() && strategyId.isNotBlank() && runMode in setOf("CASUAL", "WILD") && deckSlot in 1..9 && pid > 0 && hwnd.isNotBlank())
        val permit = Permit(requestId, strategyId, runMode, deckSlot, pid, hwnd, nowEpochMs)
        check(current.compareAndSet(null, permit)) { "nested-manual-test-deck-selection-permit" }
        return try {
            block()
        } finally {
            current.compareAndSet(permit, null)
        }
    }

    fun isValid(context: Context): Boolean {
        val permit = current.get() ?: return false
        val lease = context.activeLease ?: return false
        val actionMatchesPhase = when (permit.phase) {
            Phase.DECK_PAGE -> context.action == PAGE_ACTION
            Phase.DECK_SLOT -> context.action == SLOT_ACTION
            Phase.COMPLETE -> false
        }
        return actionMatchesPhase &&
            context.betaChannel &&
            permit.requestId == context.permitRequestId && permit.requestId == lease.requestId &&
            lease.startReserved && context.nowEpochMs < lease.expiresAtEpochMs &&
            context.strategyId == permit.strategyId && context.strategyId == lease.strategyId &&
            context.configuredMode == permit.runMode && context.configuredMode == lease.runMode &&
            context.deckSlot == permit.deckSlot && context.deckSlot == context.expectedDeckSlot &&
            context.pid == permit.pid && context.hwnd == permit.hwnd &&
            context.exactWindowVerified && context.freshForegroundSelector &&
            !context.paused && context.working && (!context.currentSessionReady || context.postResultRecoveryProof) && !context.inWar &&
            !context.activeMatchmaking && (!context.terminal || context.postResultRecoveryProof) &&
            !context.rankBarrierPending &&
            context.issuedAtEpochMs == permit.issuedAtEpochMs &&
            context.nowEpochMs >= permit.issuedAtEpochMs &&
            context.nowEpochMs - permit.issuedAtEpochMs <= MAX_AGE_MS
    }

    internal fun allows(context: Context): Boolean {
        val lease = context.activeLease ?: return false
        return context.action == PAGE_ACTION && context.betaChannel &&
            !context.permitRequestId.isNullOrBlank() && context.permitRequestId == lease.requestId &&
            lease.startReserved && context.nowEpochMs < lease.expiresAtEpochMs &&
            context.strategyId == lease.strategyId && context.configuredMode == lease.runMode &&
            context.deckSlot in 1..9 && context.deckSlot == context.expectedDeckSlot &&
            context.pid != null && context.pid > 0 && !context.hwnd.isNullOrBlank() &&
            context.exactWindowVerified && context.freshForegroundSelector &&
            !context.paused && context.working && (!context.currentSessionReady || context.postResultRecoveryProof) && !context.inWar &&
            !context.activeMatchmaking && (!context.terminal || context.postResultRecoveryProof) &&
            !context.rankBarrierPending &&
            context.nowEpochMs >= context.issuedAtEpochMs &&
            context.nowEpochMs - context.issuedAtEpochMs <= MAX_AGE_MS
    }

    /** Deterministic production-consumer seam: ActionDispatchGate delegates its startup decision here. */
    internal fun allowsDispatch(context: Context): Boolean = isSelectionAction(context.action) &&
        StartupInputAuthorizationPolicy.allows(
            action = context.action,
            currentSessionReady = context.currentSessionReady,
            freshOnlineMenuReady = false,
            betaManualTestDeckSelectionPermitValid = isValid(context),
        )

    internal fun resetForTest() = current.set(null)
}
