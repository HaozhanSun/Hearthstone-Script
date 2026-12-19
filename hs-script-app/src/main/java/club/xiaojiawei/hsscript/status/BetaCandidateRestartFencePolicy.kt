package club.xiaojiawei.hsscript.status

/**
 * Pure final-dispatch fence for the Beta candidate watchdog.  Keeping this
 * decision independent from process lookups makes stale lifecycle state and
 * every live safety veto directly regression-testable.
 */
internal object BetaCandidateRestartFencePolicy {
    data class Snapshot(
        val betaChannel: Boolean,
        val observationPresent: Boolean,
        val working: Boolean,
        val paused: Boolean,
        val inWar: Boolean,
        val mulligan: Boolean,
        val mandatoryRankSurrenderPending: Boolean = false,
        val noActiveMatchmakingEvidence: Boolean,
        val terminalInputFence: Boolean = false,
        val currentSessionReady: Boolean,
        val screen: String,
        val lifecycleTerminalLatch: Boolean,
        val authorizedTerminalVisualProof: Boolean,
        /** Completed current-game Power.log proof; lifecycle/phase latches alone do not qualify. */
        val authoritativeTerminalProof: Boolean = false,
        /** Fail closed for synthetic/forged snapshots; production callsites pass capture authority explicitly. */
        val foregroundConfirmed: Boolean = false,
        val pidMatches: Boolean,
        val hwndMatches: Boolean,
        val currentWindowVerified: Boolean,
    )

    fun rejectionReason(snapshot: Snapshot): String? {
        if (!snapshot.betaChannel) return "non-beta-channel"
        if (!snapshot.observationPresent) return "observation-missing"
        if (!snapshot.working) return "worker-not-working"
        if (snapshot.paused) return "manual-pause"
        val exactMandatoryMulligan = snapshot.mulligan &&
            snapshot.mandatoryRankSurrenderPending &&
            snapshot.screen.equals("MULLIGAN", ignoreCase = true)
        val mandatoryMulliganRestart = snapshot.inWar && exactMandatoryMulligan
        if (snapshot.inWar && !mandatoryMulliganRestart) return "active-game"
        if (snapshot.mulligan && !exactMandatoryMulligan) return "mulligan"
        if (!snapshot.noActiveMatchmakingEvidence) return "active-matchmaking-evidence"
        if (!snapshot.foregroundConfirmed) return "foreground-unverified"

        val screen = snapshot.screen.uppercase()
        val terminalState = snapshot.currentSessionReady &&
            (snapshot.lifecycleTerminalLatch || snapshot.authorizedTerminalVisualProof)
        val terminalScreen = screen in setOf(
            "RESULT",
            "RANK_PROGRESS_CONTINUATION",
            "SEASON_RANK_AWARD",
            "SEASON_RANK_AWARD_CHEST",
            "SEASON_RANK_AWARD_REWARDS",
        )
        val opponentDisconnectDialog = screen in setOf(
            "START_GAME_ERROR_DIALOG",
            "RECONNECT_FAILURE",
            "SAVED_PROGRESS_RESTART_REQUIRED",
        )
        if (opponentDisconnectDialog && snapshot.currentSessionReady && !snapshot.authoritativeTerminalProof) {
            return "opponent-disconnect-terminal-proof-missing"
        }
        val disconnectRecoveryHasProof = opponentDisconnectDialog &&
            (!snapshot.currentSessionReady || snapshot.authoritativeTerminalProof)
        if (snapshot.terminalInputFence && !disconnectRecoveryHasProof) return "terminal-input-fence"
        if (terminalState && !(terminalScreen && snapshot.currentSessionReady) && !disconnectRecoveryHasProof) {
            return "terminal-proof-or-screen-missing"
        }
        if (terminalScreen && !(terminalState && snapshot.currentSessionReady)) {
            return "terminal-reward-proof-missing"
        }
        if (!terminalScreen && !opponentDisconnectDialog && snapshot.currentSessionReady && !mandatoryMulliganRestart) {
            return "current-session-ready"
        }
        if (!terminalScreen && !opponentDisconnectDialog && terminalState) {
            return "terminal-state-without-terminal-screen"
        }
        if (!snapshot.pidMatches) return "pid-changed"
        if (!snapshot.hwndMatches) return "hwnd-changed"
        if (!snapshot.currentWindowVerified) return "current-window-unverified"
        return null
    }
}
