package club.xiaojiawei.hsscript.status

/** Re-probes the same client after dismissing a reconnect failure, without granting gameplay input. */
internal object ReconnectFailureDismissalConsumer {
    fun dismissAndRequestFreshProbe(
        working: Boolean,
        paused: Boolean,
        inWar: Boolean,
        exactFreshFailureCapture: Boolean,
        terminalCleanupPending: Boolean,
        terminalCleanupCapabilityValid: Boolean,
        dismissDialog: (terminalCleanupAuthorized: Boolean) -> Boolean,
        requestFreshProbe: () -> Unit,
    ): Boolean {
        if (!working || paused || inWar || !exactFreshFailureCapture) return false
        if (terminalCleanupPending && !terminalCleanupCapabilityValid) return false
        if (!dismissDialog(terminalCleanupPending)) return false
        requestFreshProbe()
        return true
    }
}
