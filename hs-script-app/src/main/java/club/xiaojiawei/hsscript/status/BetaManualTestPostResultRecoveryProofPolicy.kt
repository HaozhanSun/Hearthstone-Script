package club.xiaojiawei.hsscript.status

/** Require a fresh, foreground-verified result destination when selector recovery overlaps an old session. */
internal object BetaManualTestPostResultRecoveryProofPolicy {
    fun allows(
        recoveryContextActive: Boolean,
        terminalCleanupPending: Boolean,
        terminalPowerLogConfirmed: Boolean,
        exactWindowVerified: Boolean,
        foregroundVerified: Boolean,
        freshSameWindowModeStartProof: Boolean,
    ): Boolean = recoveryContextActive && !terminalCleanupPending && terminalPowerLogConfirmed &&
        exactWindowVerified && foregroundVerified && freshSameWindowModeStartProof
}
