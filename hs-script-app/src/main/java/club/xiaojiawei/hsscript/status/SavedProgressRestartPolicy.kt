package club.xiaojiawei.hsscript.status

/** Narrow authorization for the saved-progress disconnect modal. */
internal object SavedProgressRestartPolicy {
    data class Snapshot(
        val screen: String?,
        val currentSessionReady: Boolean,
        val authoritativeCompleteProof: Boolean,
        val noActiveMatchmakingEvidence: Boolean,
        val inWar: Boolean,
        val mulligan: Boolean,
        val working: Boolean,
        val paused: Boolean,
        val captureConfirmed: Boolean,
        val foregroundConfirmed: Boolean,
        val pidAndHwndPresent: Boolean,
        val currentWindowVerified: Boolean,
    )

    fun rejectionReason(snapshot: Snapshot): String? {
        if (!snapshot.working) return "worker-not-working"
        if (snapshot.paused) return "manual-pause"
        if (snapshot.inWar) return "active-game"
        if (snapshot.mulligan) return "mulligan"
        if (!snapshot.noActiveMatchmakingEvidence) return "active-matchmaking-evidence"
        if (!snapshot.screen.equals(SCREEN, ignoreCase = true)) return "saved-progress-screen-missing"
        if (snapshot.currentSessionReady && !snapshot.authoritativeCompleteProof) {
            return "current-session-without-complete-proof"
        }
        if (!snapshot.captureConfirmed || !snapshot.foregroundConfirmed || !snapshot.pidAndHwndPresent) {
            return "fresh-authorized-capture-missing"
        }
        if (!snapshot.currentWindowVerified) return "current-window-unverified"
        return null
    }

    fun isEligible(snapshot: Snapshot): Boolean = rejectionReason(snapshot) == null

    const val SCREEN = "SAVED_PROGRESS_RESTART_REQUIRED"
}
