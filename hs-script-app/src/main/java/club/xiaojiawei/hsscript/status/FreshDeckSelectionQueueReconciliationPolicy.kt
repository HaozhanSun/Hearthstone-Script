package club.xiaojiawei.hsscript.status

/** A fresh configured deck page supersedes stale queue intent only under every startup safety fence. */
internal object FreshDeckSelectionQueueReconciliationPolicy {
    fun allows(
        screenKind: String?,
        confidence: Int,
        evidence: String?,
        purpose: ScreenRecoveryCapturePurpose,
        expectedRunMode: String?,
        observedRunMode: String?,
        foregroundVerified: Boolean,
        exactWindowVerified: Boolean,
        stateStillCurrent: Boolean,
        enabledStartButtonVisible: Boolean,
        modalVisible: Boolean,
        questOverlayVisible: Boolean,
        currentSessionReady: Boolean,
        activeGame: Boolean,
        terminalOrRankFence: Boolean,
        working: Boolean,
        paused: Boolean,
    ): Boolean = screenKind == "DECK_SELECTION" && confidence >= 90 &&
        evidence in setOf("deck-selection-title", "deck-selection-title-roi", "deck-selection-start-control-visual") &&
        purpose in setOf(
            ScreenRecoveryCapturePurpose.STARTUP_CLIENT_PROBE,
            ScreenRecoveryCapturePurpose.STALE_CLIENT_PROBE,
            ScreenRecoveryCapturePurpose.IDLE_CLIENT_PROBE,
        ) && expectedRunMode in setOf("STANDARD", "WILD", "CASUAL") &&
        observedRunMode == expectedRunMode && foregroundVerified && exactWindowVerified &&
        stateStillCurrent && enabledStartButtonVisible && !modalVisible && !questOverlayVisible &&
        !currentSessionReady && !activeGame && !terminalOrRankFence && working && !paused
}
