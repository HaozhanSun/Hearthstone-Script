package club.xiaojiawei.hsscript.status

/**
 * Final, pure safety fence for a Beta restart caused by a stalled current
 * Hearthstone Power.log stream.  The timer policy is intentionally separate
 * from this fence: a stale or unbound log can never turn an elapsed timer into
 * a process-kill request.
 */
internal object BetaPowerLogNoProgressRestartPolicy {
    data class Snapshot(
        val betaChannel: Boolean,
        val working: Boolean,
        val paused: Boolean,
        val replaying: Boolean,
        val activeMatchmaking: Boolean,
        val mandatoryRankSurrenderPending: Boolean,
        val mulligan: Boolean = false,
        val currentPid: Long?,
        val expectedPid: Long?,
        val currentWindowVerified: Boolean,
        val powerLogCurrentSession: Boolean,
        val currentPowerLogPath: String?,
        val expectedPowerLogPath: String?,
        val inWar: Boolean,
        val terminalState: Boolean,
        val verifiedTerminalEvidence: Boolean,
    )

    fun rejectionReason(snapshot: Snapshot): String? {
        if (!snapshot.betaChannel) return "non-beta-channel"
        if (!snapshot.working) return "worker-not-working"
        if (snapshot.paused) return "manual-pause"
        if (snapshot.replaying) return "power-log-replay"
        if (snapshot.activeMatchmaking) return "active-matchmaking"
        if (snapshot.mandatoryRankSurrenderPending && !snapshot.mulligan) return "mandatory-rank-surrender"
        if (snapshot.currentPid == null || snapshot.expectedPid == null) return "game-process-missing"
        if (snapshot.currentPid != snapshot.expectedPid) return "game-process-changed"
        if (!snapshot.currentWindowVerified) return "game-window-unverified"
        if (!snapshot.powerLogCurrentSession) return "power-log-not-current-session"
        if (snapshot.currentPowerLogPath.isNullOrBlank() ||
            snapshot.expectedPowerLogPath.isNullOrBlank() ||
            normalize(snapshot.currentPowerLogPath) != normalize(snapshot.expectedPowerLogPath)
        ) return "power-log-lineage-changed"
        if (!snapshot.inWar && !snapshot.terminalState) return "no-active-game-or-terminal-state"
        if (snapshot.terminalState && !snapshot.verifiedTerminalEvidence) {
            return "terminal-proof-missing"
        }
        return null
    }

    private fun normalize(path: String): String =
        java.io.File(path).absoluteFile.normalize().path.lowercase()
}
