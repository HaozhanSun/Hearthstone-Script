package club.xiaojiawei.hsscript.status

import java.awt.Point
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.atomic.AtomicReference
import club.xiaojiawei.hsscriptbase.config.log

/** Fresh, process-bound proof that the visible client is at an online menu. */
internal object StartupInputReadiness {
    private data class Proof(
        val pid: Int,
        val hwnd: String,
        val screen: String,
        val observedAt: Long,
        val expectedMode: String? = null,
        val observedMode: String? = null,
        val foregroundVerified: Boolean = false,
    )
    private data class SelectedModePermit(val pid: Int, val hwnd: String, val mode: String, val observedAt: Long)
    private data class ReconnectPermit(
        val pid: Int,
        val hwnd: String,
        val point: Point,
        val expiresAt: Long,
    )
    private data class NoticeDismissPermit(
        val pid: Int,
        val hwnd: String,
        val point: Point,
        val expiresAt: Long,
    )

    private val proof = AtomicReference<Proof?>(null)
    private val postResultDeckProof = AtomicReference<Proof?>(null)
    private val selectedModePermit = AtomicReference<SelectedModePermit?>(null)
    private val reconnectPermit = AtomicReference<ReconnectPermit?>(null)
    private val noticeDismissPermit = AtomicReference<NoticeDismissPermit?>(null)
    private val betaResultConfirmationPermit = AtomicReference<NoticeDismissPermit?>(null)

    const val HUB_TRADITIONAL_BATTLE_ACTION = "mode.select-traditional"
    const val HUB_MODE_CHOOSER_PROOF_MAX_AGE_MS = 30_000L
    const val DECK_SELECTION_START_PROOF_MAX_AGE_MS = 8_000L
    const val DECK_MODE_NAVIGATION_PROOF_MAX_AGE_MS = 30_000L
    const val WILD_MODE_SELECTOR_CONTROL_PROOF_MAX_AGE_MS = 5_000L
    const val SELECTED_MODE_START_PERMIT_MAX_AGE_MS = 30_000L

    /** Recent selector observation; it may resolve UNKNOWN title OCR when minting fresh deck Start proof. */
    fun recordSelectedTournamentMode(pid: Int, hwnd: String, mode: String, now: Long = System.currentTimeMillis()) {
        if (pid <= 0 || hwnd.isBlank() || mode !in CONFIRMABLE_TOURNAMENT_MODES) {
            clearSelectedTournamentMode(pid, hwnd)
            return
        }
        selectedModePermit.set(SelectedModePermit(pid, hwnd, mode, now))
    }

    fun hasSelectedTournamentModeStartPermit(
        pid: Int,
        hwnd: String,
        mode: String?,
        now: Long = System.currentTimeMillis(),
    ): Boolean = selectedModePermit.get()?.let {
        it.pid == pid && it.hwnd == hwnd && it.mode == mode && now >= it.observedAt &&
            now - it.observedAt <= SELECTED_MODE_START_PERMIT_MAX_AGE_MS
    } == true

    fun clearSelectedTournamentMode(pid: Int? = null, hwnd: String? = null) {
        selectedModePermit.updateAndGet { current ->
            if (current != null && (pid == null || current.pid == pid) &&
                (hwnd == null || current.hwnd == hwnd)
            ) null else current
        }
    }

    fun recordOnlineMenu(
        pid: Int,
        hwnd: String,
        screen: String,
        modalVisible: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        if (pid <= 0 || hwnd.isBlank() || modalVisible || screen !in ONLINE_MENU_SCREENS) {
            invalidate(pid, hwnd)
            return
        }
        reconnectPermit.set(null)
        noticeDismissPermit.updateAndGet { current ->
            if (current != null && current.pid == pid && current.hwnd == hwnd) null else current
        }
        betaResultConfirmationPermit.updateAndGet { current ->
            if (current != null && current.pid == pid && current.hwnd == hwnd) null else current
        }
        proof.set(Proof(pid, hwnd, screen, now))
    }

    /** Narrow proof for the exact traditional-mode button on the HUB mode chooser. */
    fun recordHubModeChooser(pid: Int, hwnd: String, now: Long = System.currentTimeMillis()) {
        if (pid <= 0 || hwnd.isBlank()) {
            invalidate(pid, hwnd)
            return
        }
        reconnectPermit.set(null)
        clearSelectedTournamentMode(pid, hwnd)
        betaResultConfirmationPermit.set(null)
        proof.set(Proof(pid, hwnd, HUB_MODE_CHOOSER_SCREEN, now))
    }

    /** Narrow startup proof for the enabled Start control on an exact deck-selection screen. */
    fun recordDeckSelectionStart(
        pid: Int,
        hwnd: String,
        confidence: Int,
        evidence: String,
        expectedRunMode: String?,
        observedRunMode: String?,
        enabledStartButtonVisible: Boolean,
        modalVisible: Boolean,
        foregroundVerified: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val modeIdentityReady = expectedRunMode in CONFIRMABLE_TOURNAMENT_MODES &&
            (observedRunMode == expectedRunMode ||
                (observedRunMode == "UNKNOWN" && hasSelectedTournamentModeStartPermit(
                    pid, hwnd, expectedRunMode, now,
                )))
        if (pid <= 0 || hwnd.isBlank() || confidence < 90 ||
            evidence !in DECK_SELECTION_START_EVIDENCE || !enabledStartButtonVisible || modalVisible ||
            !modeIdentityReady
        ) {
            // A detected mismatch invalidates the independently selected mode.
            // UNKNOWN OCR does not: a fresh exact deck-selection capture plus
            // an unexpired, same-window selected-mode permit is sufficient.
            if (observedRunMode != "UNKNOWN") clearSelectedTournamentMode(pid, hwnd)
            invalidateScreenProof(pid, hwnd)
            return false
        }
        reconnectPermit.set(null)
        noticeDismissPermit.set(null)
        betaResultConfirmationPermit.set(null)
        // A fresh exact deck-title observation proves that the configured mode
        // is selected. Preserve that independent identity proof across later
        // UNKNOWN OCR frames, while keeping Start gated by this fresh enabled
        // deck-page capture. Do not mint/refresh it from UNKNOWN observations.
        if (observedRunMode == expectedRunMode) {
            recordSelectedTournamentMode(pid, hwnd, expectedRunMode!!, now)
        }
        proof.set(Proof(
            pid = pid,
            hwnd = hwnd,
            screen = DECK_SELECTION_START_SCREEN,
            observedAt = now,
            expectedMode = expectedRunMode,
            observedMode = observedRunMode,
            foregroundVerified = foregroundVerified,
        ))
        return true
    }

    /** Fresh exact deck-selection proof authorizes only the named Back-to-mode-selector action. */
    fun recordDeckSelectionModeNavigation(
        pid: Int,
        hwnd: String,
        expectedRunMode: String?,
        observedRunMode: String?,
        confidence: Int,
        evidence: String,
        enabledStartButtonVisible: Boolean,
        modalVisible: Boolean,
        wrongModeDeckTooltipVisible: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val exactWildMismatchTooltip = wrongModeDeckTooltipVisible &&
            expectedRunMode == "WILD" && observedRunMode == "STANDARD"
        if (pid <= 0 || hwnd.isBlank() || confidence < 90 ||
            evidence !in DECK_SELECTION_START_EVIDENCE ||
            (!enabledStartButtonVisible && !exactWildMismatchTooltip) || modalVisible ||
            expectedRunMode !in CONFIRMABLE_TOURNAMENT_MODES || observedRunMode == expectedRunMode
        ) {
            invalidate(pid, hwnd)
            return false
        }
        reconnectPermit.set(null)
        noticeDismissPermit.set(null)
        betaResultConfirmationPermit.set(null)
        proof.set(Proof(
            pid = pid,
            hwnd = hwnd,
            screen = DECK_SELECTION_MODE_NAV_SCREEN,
            observedAt = now,
            expectedMode = expectedRunMode,
            observedMode = observedRunMode,
        ))
        return true
    }

    /** Fresh same-window proof that the configured option was visible on the mode-selector modal. */
    fun recordConfiguredModeSelectorControl(
        pid: Int,
        hwnd: String,
        confidence: Int,
        modalVisible: Boolean,
        configuredMode: String,
        configuredModeOptionVisible: Boolean,
        structuralSelectorVisualVisible: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val previous = proof.get()
        val hasFreshMismatchAuthority = previous?.let {
            it.pid == pid && it.hwnd == hwnd && it.screen == DECK_SELECTION_MODE_NAV_SCREEN &&
                it.expectedMode == configuredMode && it.observedMode != configuredMode &&
                now >= it.observedAt && now - it.observedAt <= DECK_MODE_NAVIGATION_PROOF_MAX_AGE_MS
        } == true
        val supportedMode = configuredMode in CONFIRMABLE_TOURNAMENT_MODES
        // The structural selector proof is the exact three-card
        // Wild/Standard/Casual layout with fixed target rectangles.  It is
        // sufficient when target OCR is unavailable; otherwise require the
        // configured label or that same structural proof.
        if (pid <= 0 || hwnd.isBlank() || confidence < 90 || !modalVisible || !supportedMode ||
            !configuredModeOptionVisible && !structuralSelectorVisualVisible ||
            !hasFreshMismatchAuthority && !structuralSelectorVisualVisible
        ) return false
        proof.set(Proof(
            pid = pid,
            hwnd = hwnd,
            screen = WILD_MODE_SELECTOR_SCREEN,
            observedAt = now,
            expectedMode = configuredMode,
            observedMode = "SELECTOR",
        ))
        return true
    }

    /** Backward-compatible Wild-specific wrapper used by existing call sites/tests. */
    fun recordWildModeSelectorControl(
        pid: Int,
        hwnd: String,
        confidence: Int,
        modalVisible: Boolean,
        wildAndStandardOptionsVisible: Boolean,
        structuralSelectorVisualVisible: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Boolean = recordConfiguredModeSelectorControl(
        pid = pid,
        hwnd = hwnd,
        confidence = confidence,
        modalVisible = modalVisible,
        configuredMode = "WILD",
        configuredModeOptionVisible = wildAndStandardOptionsVisible,
        structuralSelectorVisualVisible = structuralSelectorVisualVisible,
        now = now,
    )

    fun recordStartupOnlineScreen(
        pid: Int,
        hwnd: String,
        screen: String,
        confidence: Int,
        evidence: String,
        expectedRunMode: String? = null,
        observedRunMode: String? = null,
        enabledStartButtonVisible: Boolean,
        modalVisible: Boolean,
        foregroundVerified: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Boolean = if (screen == "DECK_SELECTION") {
        recordDeckSelectionStart(
            pid = pid,
            hwnd = hwnd,
            confidence = confidence,
            evidence = evidence,
            expectedRunMode = expectedRunMode,
            observedRunMode = observedRunMode,
            enabledStartButtonVisible = enabledStartButtonVisible,
            modalVisible = modalVisible,
            foregroundVerified = foregroundVerified,
            now = now,
        )
    } else {
        val valid = pid > 0 && hwnd.isNotBlank() && screen in ONLINE_MENU_SCREENS && !modalVisible
        recordOnlineMenu(pid, hwnd, screen, modalVisible, now)
        valid
    }

    fun isDeckSelectionStartReady(
        pid: Int,
        hwnd: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean = proof.get()?.let {
        it.pid == pid && it.hwnd == hwnd && it.screen == DECK_SELECTION_START_SCREEN &&
            now >= it.observedAt && now - it.observedAt <= DECK_SELECTION_START_PROOF_MAX_AGE_MS
    } == true

    /** Bind post-result requeue permission to the exact proof minted by the terminal observer. */
    fun markPostResultDeckSelectionStart(pid: Int, hwnd: String, expectedMode: String, now: Long): Boolean {
        val current = proof.get() ?: return false
        if (current.pid != pid || current.hwnd != hwnd || current.screen != DECK_SELECTION_START_SCREEN ||
            current.expectedMode != expectedMode || current.observedMode != expectedMode ||
            current.observedAt > now || now - current.observedAt > DECK_SELECTION_START_PROOF_MAX_AGE_MS
        ) return false
        postResultDeckProof.set(current)
        return true
    }

    fun isPostResultDeckSelectionStartReady(
        pid: Int,
        hwnd: String,
        expectedMode: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val marked = postResultDeckProof.get() ?: return false
        val current = proof.get() ?: return false
        return marked === current && current.pid == pid && current.hwnd == hwnd &&
            current.screen == DECK_SELECTION_START_SCREEN && current.expectedMode == expectedMode &&
            current.observedMode == expectedMode && current.foregroundVerified && now >= current.observedAt &&
            now - current.observedAt <= DECK_SELECTION_START_PROOF_MAX_AGE_MS
    }

    /** Fresh deck-page proof that was captured while the exact game window was foreground verified. */
    fun isForegroundVerifiedDeckSelectionReady(
        pid: Int,
        hwnd: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean = proof.get()?.let {
        it.pid == pid && it.hwnd == hwnd && it.screen == DECK_SELECTION_START_SCREEN &&
            it.foregroundVerified && now >= it.observedAt &&
            now - it.observedAt <= DECK_SELECTION_START_PROOF_MAX_AGE_MS
    } == true

    /** Fresh enabled Start proof for the exact configured mode and foreground game window. */
    fun isForegroundVerifiedConfiguredModeDeckSelectionReady(
        pid: Int,
        hwnd: String,
        expectedMode: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean = proof.get()?.let {
        it.pid == pid && it.hwnd == hwnd && it.screen == DECK_SELECTION_START_SCREEN &&
            it.expectedMode == expectedMode && it.observedMode == expectedMode && it.foregroundVerified &&
            now >= it.observedAt && now - it.observedAt <= DECK_SELECTION_START_PROOF_MAX_AGE_MS
    } == true

    fun isDeckSelectionModeNavigationReady(
        pid: Int,
        hwnd: String,
        now: Long = System.currentTimeMillis(),
        expectedMode: String? = null,
    ): Boolean = proof.get()?.let {
        it.pid == pid && it.hwnd == hwnd && it.screen == DECK_SELECTION_MODE_NAV_SCREEN &&
            now >= it.observedAt && now - it.observedAt <= DECK_MODE_NAVIGATION_PROOF_MAX_AGE_MS &&
            (expectedMode == null || it.expectedMode == expectedMode && it.observedMode != expectedMode)
    } == true

    fun isWildModeSelectorControlReady(
        pid: Int,
        hwnd: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean = proof.get()?.let {
        it.pid == pid && it.hwnd == hwnd && it.screen == WILD_MODE_SELECTOR_SCREEN &&
            it.expectedMode == "WILD" && it.observedMode != "WILD" &&
            now >= it.observedAt && now - it.observedAt <= WILD_MODE_SELECTOR_CONTROL_PROOF_MAX_AGE_MS
    } == true

    fun isConfiguredModeSelectorControlReady(
        pid: Int,
        hwnd: String,
        expectedMode: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean = proof.get()?.let {
        it.pid == pid && it.hwnd == hwnd && it.screen == WILD_MODE_SELECTOR_SCREEN &&
            it.expectedMode == expectedMode && it.observedMode != expectedMode &&
            now >= it.observedAt && now - it.observedAt <= WILD_MODE_SELECTOR_CONTROL_PROOF_MAX_AGE_MS
    } == true

    fun invalidate(pid: Int? = null, hwnd: String? = null) {
        invalidateScreenProof(pid, hwnd)
        clearSelectedTournamentMode(pid, hwnd)
    }

    /**
     * Clear only the transient screen proof when a transition frame is
     * incomplete.  The selected-mode permit is independent authority for a
     * later exact deck/Start capture and must survive a transient UNKNOWN or
     * disabled-control result-page frame in the same verified window.
     */
    internal fun invalidateScreenProofPreservingSelectedMode(pid: Int? = null, hwnd: String? = null) {
        invalidateScreenProof(pid, hwnd)
    }

    private fun invalidateScreenProof(pid: Int? = null, hwnd: String? = null) {
        proof.updateAndGet { current ->
            if (current != null && (pid == null || current.pid == pid) &&
                (hwnd == null || current.hwnd == hwnd)
            ) null else current
        }
        reconnectPermit.set(null)
        noticeDismissPermit.updateAndGet { current ->
            if (current != null && (pid == null || current.pid == pid) &&
                (hwnd == null || current.hwnd == hwnd)
            ) null else current
        }
        betaResultConfirmationPermit.updateAndGet { current ->
            if (current != null && (pid == null || current.pid == pid) &&
                (hwnd == null || current.hwnd == hwnd)
            ) null else current
        }
    }

    fun isMenuReady(pid: Int, hwnd: String, mode: String?): Boolean =
        proof.get()?.let { it.pid == pid && it.hwnd == hwnd && mode in allowedModesByScreen[it.screen].orEmpty() } == true

    fun isHubTraditionalBattleSelectionReady(
        pid: Int,
        hwnd: String,
        mode: String?,
        now: Long = System.currentTimeMillis(),
    ): Boolean = proof.get()?.let {
        it.pid == pid && it.hwnd == hwnd && it.screen == HUB_MODE_CHOOSER_SCREEN && mode == "HUB" &&
            now >= it.observedAt && now - it.observedAt <= HUB_MODE_CHOOSER_PROOF_MAX_AGE_MS
    } == true

    /** Traditional Battle consumes the exact observed chooser proof; another click needs a fresh capture. */
    fun consumeHubModeChooser(pid: Int, hwnd: String, now: Long = System.currentTimeMillis()): Boolean {
        val current = proof.get() ?: return false
        if (current.pid != pid || current.hwnd != hwnd || current.screen != HUB_MODE_CHOOSER_SCREEN ||
            now < current.observedAt || now - current.observedAt > HUB_MODE_CHOOSER_PROOF_MAX_AGE_MS
        ) return false
        return proof.compareAndSet(current, null)
    }

    fun issueReconnectPermit(pid: Int, hwnd: String, point: Point, now: Long): Boolean {
        if (pid <= 0 || hwnd.isBlank() || point.x < 0 || point.y < 0) return false
        proof.set(null)
        selectedModePermit.set(null)
        reconnectPermit.set(ReconnectPermit(pid, hwnd, Point(point), now + RECONNECT_PERMIT_LIFETIME_MS))
        return true
    }

    fun hasReconnectPermit(now: Long = System.currentTimeMillis()): Boolean =
        reconnectPermit.get()?.let { now <= it.expiresAt } == true

    fun reconnectPermitMatches(pid: Int, hwnd: String, point: Point, now: Long): Boolean =
        reconnectPermit.get()?.let {
            now <= it.expiresAt && it.pid == pid && it.hwnd == hwnd && it.point == point
        } == true

    fun consumeReconnectPermit(pid: Int, hwnd: String, point: Point, now: Long): Boolean {
        val current = reconnectPermit.get() ?: return false
        return current.pid == pid && current.hwnd == hwnd && current.point == point &&
            now <= current.expiresAt && reconnectPermit.compareAndSet(current, null)
    }

    fun issueNoticeDismissPermit(pid: Int, hwnd: String, point: Point, now: Long): Boolean {
        if (pid <= 0 || hwnd.isBlank() || point.x < 0 || point.y < 0) return false
        proof.set(null)
        reconnectPermit.set(null)
        noticeDismissPermit.set(
            NoticeDismissPermit(pid, hwnd, Point(point), now + StartupNoticeRecoveryPolicy.PERMIT_LIFETIME_MS),
        )
        return true
    }

    fun issueBetaResultConfirmationPermit(pid: Int, hwnd: String, point: Point, now: Long): Boolean {
        if (pid <= 0 || hwnd.isBlank() || point.x < 0 || point.y < 0) return false
        proof.set(null)
        reconnectPermit.set(null)
        noticeDismissPermit.set(null)
        betaResultConfirmationPermit.set(
            NoticeDismissPermit(pid, hwnd, Point(point), now + BetaStartupResultConfirmationPolicy.PERMIT_LIFETIME_MS),
        )
        return true
    }

    fun hasBetaResultConfirmationPermit(pid: Int, hwnd: String, point: Point, now: Long): Boolean =
        betaResultConfirmationPermit.get()?.let {
            now <= it.expiresAt && it.pid == pid && it.hwnd == hwnd && it.point == point
        } == true

    fun hasBetaResultConfirmationPermit(pid: Int, hwnd: String, now: Long): Boolean =
        betaResultConfirmationPermit.get()?.let { now <= it.expiresAt && it.pid == pid && it.hwnd == hwnd } == true

    fun consumeBetaResultConfirmationPermit(pid: Int, hwnd: String, point: Point, now: Long): Boolean {
        val current = betaResultConfirmationPermit.get() ?: return false
        return current.pid == pid && current.hwnd == hwnd && current.point == point &&
            now <= current.expiresAt && betaResultConfirmationPermit.compareAndSet(current, null)
    }

    fun hasNoticeDismissPermit(pid: Int, hwnd: String, point: Point, now: Long): Boolean =
        noticeDismissPermit.get()?.let {
            now <= it.expiresAt && it.pid == pid && it.hwnd == hwnd && it.point == point
        } == true

    fun hasNoticeDismissPermit(pid: Int, hwnd: String, now: Long): Boolean =
        noticeDismissPermit.get()?.let { now <= it.expiresAt && it.pid == pid && it.hwnd == hwnd } == true

    fun consumeNoticeDismissPermit(pid: Int, hwnd: String, point: Point, now: Long): Boolean {
        val current = noticeDismissPermit.get() ?: return false
        return current.pid == pid && current.hwnd == hwnd && current.point == point &&
            now <= current.expiresAt && noticeDismissPermit.compareAndSet(current, null)
    }

    internal fun resetForTest() {
        proof.set(null)
        postResultDeckProof.set(null)
        reconnectPermit.set(null)
        noticeDismissPermit.set(null)
        betaResultConfirmationPermit.set(null)
    }

    private val ONLINE_MENU_SCREENS = setOf(
        "HOME", "TOURNAMENT", "DECK_SELECTION", "HOME_TASK_OVERLAY",
        "GAME_MODE", "COLLECTION", "PACK_OPENING", "SHOP_OVERLAY",
    )

    private const val HUB_MODE_CHOOSER_SCREEN = "HUB_MODE_CHOOSER"
    private const val DECK_SELECTION_START_SCREEN = "DECK_SELECTION_START"
    private const val DECK_SELECTION_MODE_NAV_SCREEN = "DECK_SELECTION_MODE_NAV"
    private const val WILD_MODE_SELECTOR_SCREEN = "WILD_MODE_SELECTOR_CONTROL"
    internal val CONFIRMABLE_TOURNAMENT_MODES = setOf("STANDARD", "WILD", "CASUAL")
    private val DECK_SELECTION_START_EVIDENCE = setOf(
        "deck-selection-title", "deck-selection-title-roi", "deck-selection-start-control-visual",
        ResultDeckSelectionStartProofPolicy.FAST_VISUAL_EVIDENCE,
    )

    private val allowedModesByScreen = mapOf(
        "HOME" to setOf("HUB"),
        "HOME_TASK_OVERLAY" to setOf("HUB"),
        "TOURNAMENT" to setOf("TOURNAMENT"),
        "DECK_SELECTION" to setOf("TOURNAMENT"),
        "GAME_MODE" to setOf("GAME_MODE"),
        "COLLECTION" to setOf("COLLECTIONMANAGER"),
        "PACK_OPENING" to setOf("PACKOPENING"),
        "SHOP_OVERLAY" to setOf("HUB"),
    )

    const val RECONNECT_PERMIT_LIFETIME_MS = 2_000L
}

/** Pure startup barrier shared by the last dispatch gate and offline policy tests. */
internal object StartupInputAuthorizationPolicy {
    /** Recovery may touch the selected deck only after the exact fresh mode-matched Start proof exists. */
    fun dispatchDeckSelectionRecoveryIfReady(
        startupScreenConfirmed: Boolean,
        dispatch: () -> Unit,
    ): Boolean {
        if (!startupScreenConfirmed) return false
        dispatch()
        return true
    }

    fun allowsHubTraditionalBattleSelection(
        action: String,
        processId: Int?,
        hwnd: String?,
        exactWindowVerified: Boolean,
        freshHubChooserReady: Boolean,
        currentSessionReady: Boolean = false,
        activeGame: Boolean = false,
        activeMatchmaking: Boolean = false,
        terminal: Boolean = false,
    ): Boolean = action == StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION &&
        processId != null && processId > 0 && !hwnd.isNullOrBlank() && exactWindowVerified &&
        freshHubChooserReady && !currentSessionReady && !activeGame && !activeMatchmaking && !terminal

    fun allowsDeckSelectionStart(
        action: String,
        processId: Int?,
        hwnd: String?,
        exactWindowVerified: Boolean,
        freshDeckSelectionStartReady: Boolean,
    ): Boolean = action == "matchmaking.start" &&
        processId != null && processId > 0 && !hwnd.isNullOrBlank() && exactWindowVerified &&
        freshDeckSelectionStartReady

    fun allows(
        action: String,
        currentSessionReady: Boolean,
        freshOnlineMenuReady: Boolean,
        reconnectPermitValid: Boolean = false,
        terminalCleanupCapabilityValid: Boolean = false,
        rankSurrenderCapabilityValid: Boolean = false,
        startupTraditionalBattleSelectionReady: Boolean = false,
        startupNoticeDismissPermitValid: Boolean = false,
        betaResultConfirmationPermitValid: Boolean = false,
        startupQuestOverlayDismissPermitValid: Boolean = false,
        seasonRankAwardContinuePermitValid: Boolean = false,
        seasonRankAwardChestOpenPermitValid: Boolean = false,
        seasonRankAwardRewardsContinuePermitValid: Boolean = false,
        freshDeckSelectionStartReady: Boolean = false,
        freshDeckSelectionSelectReady: Boolean = false,
        selectedModeStartPermitValid: Boolean = false,
        betaManualTestDeckSelectionPermitValid: Boolean = false,
        betaScheduledDeckSelectionPermitValid: Boolean = false,
        startupDeckSelectionModeNavigationReady: Boolean = false,
    ): Boolean = if (action == StartupNoticeRecoveryPolicy.DISPATCH_ACTION) {
        // A non-empty Power.log can make the session model ready while the
        // client is still on this modal. The exact permit plus final active
        // game/queue checks remain decisive for this one known button.
        startupNoticeDismissPermitValid
    } else if (action == BetaStartupResultConfirmationPolicy.DISPATCH_ACTION) {
        betaResultConfirmationPermitValid
    } else if (action in setOf(
            StartupDeckModeNavigationPolicy.ACTION,
            StartupDeckModeNavigationPolicy.OPEN_SELECTOR_ACTION,
            StartupDeckModeNavigationPolicy.SELECT_WILD_ACTION,
            StartupDeckModeNavigationPolicy.SELECT_CONFIGURED_MODE_ACTION,
        )
    ) {
        startupDeckSelectionModeNavigationReady
    } else if (StartupQuestOverlayDismissPolicy.allowedDispatchAction(action)) {
        // The promo-close action is a separate, point-bound permit. It must
        // cross the final startup gate, but never inherit generic startup or
        // gameplay input authorization.
        startupQuestOverlayDismissPermitValid
    } else if (action == SeasonRankAwardRecoveryPolicy.DISPATCH_ACTION) {
        seasonRankAwardContinuePermitValid
    } else if (action == SeasonRankAwardRecoveryPolicy.OPEN_CHEST_ACTION) {
        seasonRankAwardChestOpenPermitValid
    } else if (action == SeasonRankAwardRecoveryPolicy.REWARDS_CONTINUE_ACTION) {
        seasonRankAwardRewardsContinuePermitValid
        } else if (BetaManualTestDeckSelectionPermit.isSelectionAction(action)) {
        betaManualTestDeckSelectionPermitValid
    } else if (BetaScheduledDeckSelectionPermit.isSelectionAction(action)) {
        betaScheduledDeckSelectionPermitValid
    } else if (action == "matchmaking.start") {
        // Mode-selection proof alone is not enough: the only button this path
        // authorizes is on the freshly captured, enabled deck-selection screen.
        // recordDeckSelectionStart already requires matching visible mode or a
        // same-window selected-mode permit when title OCR is UNKNOWN.
        freshDeckSelectionStartReady
    } else if (action == "matchmaking.select-deck") {
        // Deck page/slot selection precedes Start under the same fresh
        // deck-selection capture. A pre-session client (empty Power.log)
        // can prove Start yet never select its deck, so recovery loops
        // forever. Only the caller's stricter foreground-verified,
        // configured-mode select proof authorizes this; the Start-only
        // proof above must not.
        currentSessionReady || freshOnlineMenuReady || freshDeckSelectionSelectReady
    } else currentSessionReady || freshOnlineMenuReady ||
        (action.startsWith("startup.") && action != StartupNoticeRecoveryPolicy.DISPATCH_ACTION) ||
        (action == StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION &&
            startupTraditionalBattleSelectionReady) ||
        (action == "recovery.reconnect" && reconnectPermitValid) ||
        (action == "terminal-result.dismiss" && terminalCleanupCapabilityValid) ||
        (action == "surrender.request" && rankSurrenderCapabilityValid)

    fun mayIssuePreSessionReconnectPermit(
        screenKind: String,
        currentSessionReady: Boolean,
        activeGame: Boolean,
        activeMatchmaking: Boolean,
        freshCapture: Boolean,
        exactWindowAndForeground: Boolean,
    ): Boolean = screenKind.equals("RECONNECT", ignoreCase = true) && !currentSessionReady &&
        !activeGame && !activeMatchmaking && freshCapture && exactWindowAndForeground
}

/** Call-site handoff keeps HUB entry on one named action and never falls back to a generic click. */
internal object StartupModeEntryDispatchPolicy {
    private val focusTransactionLock = ReentrantLock()
    private val activeModeEntry = AtomicReference<Pair<Int, String>?>(null)

    fun dispatchTraditionalBattleIfReady(
        chooserProofFresh: Boolean,
        paused: Boolean,
        processId: Int,
        hwnd: String,
        dispatch: (String) -> Boolean,
    ): Boolean {
        if (paused || !chooserProofFresh || processId <= 0 || hwnd.isBlank()) {
            log.info {
                "STARTUP_MODE_ENTRY_DISPATCH_BLOCKED reason=" +
                    when {
                        paused -> "paused"
                        !chooserProofFresh -> "chooser-proof-missing-or-stale"
                        processId <= 0 -> "invalid-process"
                        else -> "invalid-window"
                    } + " pid=$processId hwnd=${hwnd.ifBlank { "none" }} action=" +
                    StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION
            }
            return false
        }
        val waitStartedAt = System.nanoTime()
        val acquired = try {
            focusTransactionLock.tryLock(3, TimeUnit.SECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) {
            log.warn {
                "STARTUP_MODE_ENTRY_DISPATCH_BLOCKED reason=focus-transaction-timeout pid=$processId " +
                    "hwnd=$hwnd waitMs=${(System.nanoTime() - waitStartedAt) / 1_000_000L} action=" +
                    StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION
            }
            return false
        }
        val identity = processId to hwnd
        activeModeEntry.set(identity)
        return try {
            val accepted = dispatch(StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION)
            val proofConsumed = accepted && StartupInputReadiness.consumeHubModeChooser(processId, hwnd)
            log.info {
                "STARTUP_MODE_ENTRY_DISPATCH_RESULT result=${if (accepted) "ACCEPTED" else "REJECTED"} " +
                    "pid=$processId hwnd=$hwnd waitMs=${(System.nanoTime() - waitStartedAt) / 1_000_000L} " +
                    "action=${StartupInputReadiness.HUB_TRADITIONAL_BATTLE_ACTION} proofConsumed=$proofConsumed " +
                    "retry=FRESH_HUB_SCREEN_PROBE_ONLY"
            }
            accepted
        } finally {
            activeModeEntry.compareAndSet(identity, null)
            focusTransactionLock.unlock()
        }
    }

    /**
     * Captures skip focus changes while mode-entry input owns the same HWND.
     * A bounded wait is available for the final Start proof: it may arrive
     * while a short, already-authorized mode-entry transaction still owns the
     * lock. The wait never captures concurrently with that transaction and
     * still fails closed when the bounded window expires.
     */
    fun <T> withRecoveryCapture(
        processId: Int,
        hwnd: String,
        waitMillis: Long = 0L,
        capture: () -> T,
    ): T? {
        val identity = processId to hwnd
        if (waitMillis <= 0L && activeModeEntry.get() == identity) return null
        val deadline = if (waitMillis > 0L) {
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
        } else {
            0L
        }
        if (waitMillis > 0L) {
            while (activeModeEntry.get() == identity) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0L) return null
                try {
                    Thread.sleep(minOf(25L, TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)))
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
        val acquired = try {
            if (waitMillis > 0L) {
                val remainingNanos = deadline - System.nanoTime()
                remainingNanos > 0L && focusTransactionLock.tryLock(
                    TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L),
                    TimeUnit.MILLISECONDS,
                )
            } else {
                focusTransactionLock.tryLock()
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) return null
        return try {
            if (activeModeEntry.get() == identity) null else capture()
        } finally {
            focusTransactionLock.unlock()
        }
    }

    internal fun isModeEntryInFlight(processId: Int, hwnd: String): Boolean =
        activeModeEntry.get() == (processId to hwnd)
}

/** Throttle read-only chooser probes when the runtime mode is HUB but its one-use proof is absent. */
internal object StartupModeEntryReprobePolicy {
    const val MIN_INTERVAL_MS = 15_000L
    private data class ProbeRequest(val pid: Int, val hwnd: String, val atMs: Long)
    private val lastProbeRequest = AtomicReference<ProbeRequest?>(null)

    fun shouldRequestFreshProbe(
        pid: Int,
        hwnd: String,
        currentMode: String?,
        currentSessionReady: Boolean,
        nowMs: Long,
        working: Boolean,
        paused: Boolean,
        chooserProofFresh: Boolean,
        activeGame: Boolean,
        activeQueue: Boolean,
        terminal: Boolean,
    ): Boolean {
        if (pid <= 0 || hwnd.isBlank() || currentMode != "HUB" || currentSessionReady ||
            !working || paused || chooserProofFresh || activeGame || activeQueue || terminal || nowMs <= 0L
        ) {
            return false
        }
        while (true) {
            val previous = lastProbeRequest.get()
            if (previous != null && previous.pid == pid && previous.hwnd == hwnd &&
                (nowMs < previous.atMs || nowMs - previous.atMs < MIN_INTERVAL_MS)
            ) return false
            if (lastProbeRequest.compareAndSet(previous, ProbeRequest(pid, hwnd, nowMs))) return true
        }
    }

    internal fun resetForTest() = lastProbeRequest.set(null)
}

/**
 * Re-enter the configured mode strategy when a fresh HUB chooser is observed
 * but the mode state machine is already idle. The chooser proof authorizes
 * only the named Traditional Battle action; this gate merely restores the
 * strategy callback that schedules that action. It must not infer a mode
 * from pixels or wake a strategy without one confirmed runtime selection.
 */
internal object StartupHubStrategyReentryPolicy {
    const val MIN_INTERVAL_MS = 15_000L

    private data class ReentryRequest(val pid: Int, val hwnd: String, val atMs: Long)
    private val lastReentryRequest = AtomicReference<ReentryRequest?>(null)

    fun shouldReenter(
        pid: Int,
        hwnd: String,
        currentMode: String?,
        runtimeSelection: RuntimeSelectionSnapshot,
        betaChannel: Boolean,
        nowMs: Long,
        working: Boolean,
        paused: Boolean,
        modalVisible: Boolean,
        currentSessionReady: Boolean,
        activeGame: Boolean,
        activeQueue: Boolean,
        terminal: Boolean,
    ): Boolean {
        val configuredRunSelection = runtimeSelection.confirmed &&
            runtimeSelection.runMode != null &&
            !runtimeSelection.strategyId.isNullOrBlank() &&
            runtimeSelection.deckSlot != null
        if (pid <= 0 || hwnd.isBlank() || currentMode != "HUB" || !configuredRunSelection || !betaChannel ||
            nowMs <= 0L || !working || paused || modalVisible || currentSessionReady || activeGame ||
            activeQueue || terminal
        ) {
            return false
        }
        while (true) {
            val previous = lastReentryRequest.get()
            if (previous != null && previous.pid == pid && previous.hwnd == hwnd &&
                (nowMs < previous.atMs || nowMs - previous.atMs < MIN_INTERVAL_MS)
            ) return false
            if (lastReentryRequest.compareAndSet(previous, ReentryRequest(pid, hwnd, nowMs))) return true
        }
    }

    internal fun resetForTest() = lastReentryRequest.set(null)
}
