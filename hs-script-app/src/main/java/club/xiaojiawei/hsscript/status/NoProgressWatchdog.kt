package club.xiaojiawei.hsscript.status

/**
 * A pure, bounded policy for a live client whose authoritative event stream
 * or input path has stopped making progress.  The caller owns screen capture
 * and recovery side effects; this class only decides what is safe to do next.
 *
 * A log message is not treated as progress.  Progress is a changed
 * Power.log lineage/cursor or an explicitly observed authoritative state
 * transition.  This distinction is important when a worker keeps logging
 * retries while Windows is sending them to another foreground window.
 */
internal class NoProgressWatchdog(
    private val noProgressTimeoutMs: Long = DEFAULT_NO_PROGRESS_TIMEOUT_MS,
    private val foregroundFailureThreshold: Int = DEFAULT_FOREGROUND_FAILURE_THRESHOLD,
    private val maxRecoveryAttempts: Int = DEFAULT_MAX_RECOVERY_ATTEMPTS,
    /**
     * The legacy watchdog treats Mulligan/opponent-turn/animation as
     * indefinitely expected.  Beta's Power.log watchdog opts into a bounded
     * current-session recovery only after its final process/session gates run.
     */
    private val recoverExpectedLivePhases: Boolean = false,
    /** Terminal/result recovery is opt-in because the old caller has no proof seam. */
    private val recoverVerifiedTerminalNoProgress: Boolean = false,
    /** A fresh PID/log lineage is a new observation baseline for Beta. */
    private val resetOnLineageChange: Boolean = false,
    /** Beta must dispatch at the 120s boundary, not spend a rebind tick first. */
    private val restartImmediatelyOnNoProgressTimeout: Boolean = false,
    /** Beta may trust a current-session log/window even when visual capture is unreadable. */
    private val recoverUnconfirmedCurrentSessionNoProgress: Boolean = false,
    /** Beta bounds a verified current-session menu/search classification too. */
    private val recoverMenuOrMatchingNoProgress: Boolean = false,
    /** Beta may bound a verified pre-session client with an empty Power.log. */
    private val recoverUnboundCurrentSessionNoProgress: Boolean = false,
) {

    enum class ScreenExpectation {
        STARTUP,
        PADDLEX_INITIALIZATION,
        OPPONENT_TURN,
        ANIMATION,
        MULLIGAN,
        RESULT,
        EXTERNAL_MODAL,
        ACTIVE_GAMEPLAY,
        MENU_OR_MATCHING,
        UNKNOWN,
    }

    enum class RecoveryAction {
        WAIT,
        WAIT_EXPECTED,
        NOOP_RESULT,
        DISMISS_EXTERNAL_MODAL,
        REBIND,
        RESTART,
        RECOVERY_RETRY_BACKOFF,
    }

    data class Snapshot(
        val nowMs: Long,
        val mode: String,
        val expectedMode: String,
        val screen: ScreenExpectation,
        val processAlive: Boolean,
        val currentPid: Long?,
        val boundPid: Long?,
        val windowPresent: Boolean,
        val foregroundMatches: Boolean = true,
        val foregroundFailureCount: Int = 0,
        val powerLogPath: String?,
        val boundPowerLogPath: String?,
        val powerLogPosition: Long,
        val powerLogLength: Long,
        val powerLogAgeMs: Long,
        val authoritativeTransition: Boolean = false,
        val paddlexInitializing: Boolean = false,
        val powerLogUsable: Boolean = false,
        val authoritativeLiveMatch: Boolean = false,
        val screenConfirmed: Boolean = false,
        /** A terminal timer is valid only after current-session result proof. */
        val verifiedTerminalEvidence: Boolean = false,
        /** Fresh queue evidence is a hard veto for the pre-session watchdog. */
        val activeMatchmakingEvidence: Boolean = false,
    )

    data class Decision(
        val action: RecoveryAction,
        val reason: String,
        val elapsedNoProgressMs: Long,
        val recoveryAttempt: Int,
    )

    companion object {
        const val DEFAULT_NO_PROGRESS_TIMEOUT_MS = 180_000L
        const val DEFAULT_FOREGROUND_FAILURE_THRESHOLD = 3
        const val DEFAULT_MAX_RECOVERY_ATTEMPTS = 2
    }

    private var baselineFingerprint: String? = null
    private var noProgressSinceMs: Long? = null
    private var recoveryAttempts = 0
    private var unboundMissingProcessSinceMs: Long? = null
    private var unboundMissingProcessRecoveryAtMs: Long? = null
    private var unboundCurrentSessionFingerprint: String? = null
    private var unboundCurrentSessionSinceMs: Long? = null

    fun reset() {
        baselineFingerprint = null
        noProgressSinceMs = null
        recoveryAttempts = 0
        unboundMissingProcessSinceMs = null
        unboundMissingProcessRecoveryAtMs = null
        unboundCurrentSessionFingerprint = null
        unboundCurrentSessionSinceMs = null
    }

    fun observe(snapshot: Snapshot): Decision {
        val terminalRecoveryEligible = snapshot.screen == ScreenExpectation.RESULT &&
            recoverVerifiedTerminalNoProgress &&
            snapshot.verifiedTerminalEvidence &&
            snapshot.powerLogUsable
        if (snapshot.screen == ScreenExpectation.RESULT && !terminalRecoveryEligible) {
            return decision(RecoveryAction.NOOP_RESULT, "result-screen-priority", snapshot.nowMs)
        }
        // A reconstructed live match (including Mulligan) is stronger evidence
        // than stale STARTUP mode. Never feed it to the starter/relaunch chain.
        if (snapshot.authoritativeLiveMatch && !recoverExpectedLivePhases && !terminalRecoveryEligible) {
            val processLineageChanged = snapshot.currentPid != null && snapshot.boundPid != null &&
                snapshot.currentPid != snapshot.boundPid
            if (!snapshot.processAlive || snapshot.currentPid == null) {
                return recoverOrBackoff("live-match-process-missing", snapshot.nowMs)
            }
            if (processLineageChanged) {
                return recoverOrBackoff("live-match-process-lineage-changed", snapshot.nowMs)
            }
            return decision(RecoveryAction.WAIT_EXPECTED, "live-match-preserved", snapshot.nowMs)
        }
        if (snapshot.activeMatchmakingEvidence && !snapshot.authoritativeLiveMatch &&
            !terminalRecoveryEligible
        ) {
            unboundCurrentSessionFingerprint = null
            unboundCurrentSessionSinceMs = null
            return decision(RecoveryAction.WAIT_EXPECTED, "active-matchmaking-fenced", snapshot.nowMs)
        }
        // With no live-match evidence and no game process, an absent Power.log
        // must not hold recovery in WAIT_EXPECTED forever. Still require a full
        // bounded observation window, and space each retry by the same window.
        // A live process with an unbound log remains non-actionable below.
        if ((!snapshot.processAlive || snapshot.currentPid == null) && !snapshot.powerLogUsable) {
            val since = unboundMissingProcessSinceMs ?: snapshot.nowMs.also {
                unboundMissingProcessSinceMs = it
            }
            val elapsed = (snapshot.nowMs - since).coerceAtLeast(0L)
            val lastRecovery = unboundMissingProcessRecoveryAtMs
            if (elapsed < noProgressTimeoutMs ||
                (lastRecovery != null && snapshot.nowMs - lastRecovery < noProgressTimeoutMs)
            ) {
                return decision(RecoveryAction.WAIT_EXPECTED, "process-missing-unbound-log-grace", snapshot.nowMs)
            }
            val recovery = recoverOrBackoff("process-missing-unbound-power-log", snapshot.nowMs)
            if (recovery.action != RecoveryAction.WAIT) unboundMissingProcessRecoveryAtMs = snapshot.nowMs
            return recovery
        }
        if (!snapshot.powerLogUsable && recoverUnboundCurrentSessionNoProgress &&
            snapshot.processAlive && snapshot.currentPid != null &&
            !snapshot.authoritativeLiveMatch && !snapshot.verifiedTerminalEvidence
        ) {
            // A transient capture or focus gap preserves the same session
            // baseline but cannot itself authorize a restart. The caller's
            // final Beta fence still revalidates the exact process and window.
            if (!snapshot.windowPresent || !snapshot.foregroundMatches) {
                return decision(
                    RecoveryAction.WAIT_EXPECTED,
                    "unbound-current-session-authority-gap",
                    snapshot.nowMs,
                )
            }
            val fingerprint = "${snapshot.currentPid}|${snapshot.boundPid}|${snapshot.windowPresent}"
            val changed = unboundCurrentSessionFingerprint != null &&
                unboundCurrentSessionFingerprint != fingerprint
            if (unboundCurrentSessionFingerprint == null || changed || snapshot.authoritativeTransition) {
                unboundCurrentSessionFingerprint = fingerprint
                unboundCurrentSessionSinceMs = snapshot.nowMs
                return decision(
                    RecoveryAction.WAIT_EXPECTED,
                    if (changed) "unbound-current-session-new-lineage" else "unbound-current-session-baseline",
                    snapshot.nowMs,
                )
            }
            val since = unboundCurrentSessionSinceMs ?: snapshot.nowMs.also {
                unboundCurrentSessionSinceMs = it
            }
            val elapsed = (snapshot.nowMs - since).coerceAtLeast(0L)
            if (elapsed < noProgressTimeoutMs) {
                return decision(RecoveryAction.WAIT_EXPECTED, "unbound-current-session-grace", snapshot.nowMs)
            }
            return recoverOrBackoff(
                "unbound-current-session-timeout",
                snapshot.nowMs,
                immediate = restartImmediatelyOnNoProgressTimeout,
            )
        }
        unboundCurrentSessionFingerprint = null
        unboundCurrentSessionSinceMs = null
        // An absent/unbound/unreadable Power.log is UNKNOWN, not evidence that
        // a live process is stuck unless the exact Beta pre-session policy
        // above has established the bounded current-process observation.
        if (!snapshot.powerLogUsable) {
            return decision(RecoveryAction.WAIT_EXPECTED, "power-log-unbound-or-unusable", snapshot.nowMs)
        }
        val currentSessionWindowEvidence = recoverUnconfirmedCurrentSessionNoProgress &&
            snapshot.processAlive && snapshot.currentPid != null && snapshot.windowPresent &&
            snapshot.powerLogUsable
        if (!snapshot.screenConfirmed && !currentSessionWindowEvidence) {
            return decision(RecoveryAction.WAIT_EXPECTED, "screen-evidence-unconfirmed", snapshot.nowMs)
        }
        val firstObservation = baselineFingerprint == null
        val processLineageChanged = !firstObservation &&
            snapshot.currentPid != null && snapshot.boundPid != null &&
                snapshot.currentPid != snapshot.boundPid
        if (processLineageChanged) {
            if (resetOnLineageChange) {
                return markRecoveryProgress(snapshot, "process-replaced-new-session")
            }
            if (recoveryAttempts > 0) {
                return markRecoveryProgress(snapshot, "process-replaced-after-recovery")
            }
            return recoverOrBackoff("process-replaced", snapshot.nowMs)
        }
        val logLineageChanged = !firstObservation && snapshot.boundPowerLogPath != null &&
            snapshot.powerLogPath != snapshot.boundPowerLogPath
        if (logLineageChanged) {
            if (resetOnLineageChange) {
                return markRecoveryProgress(snapshot, "power-log-rebound-new-session")
            }
            if (recoveryAttempts > 0) {
                return markRecoveryProgress(snapshot, "power-log-rebound-after-recovery")
            }
            return recoverOrBackoff("stale-power-log-lineage", snapshot.nowMs)
        }

        val fingerprint = fingerprint(snapshot)
        val changed = baselineFingerprint != null && baselineFingerprint != fingerprint
        if (baselineFingerprint == null || changed || snapshot.authoritativeTransition) {
            baselineFingerprint = fingerprint
            noProgressSinceMs = snapshot.nowMs
            if (changed || snapshot.authoritativeTransition) recoveryAttempts = 0
            return decision(
                RecoveryAction.WAIT,
                if (changed) "authoritative-progress" else "baseline",
                snapshot.nowMs,
            )
        }
        if (noProgressSinceMs == null) noProgressSinceMs = snapshot.nowMs

        val elapsed = snapshot.nowMs - (noProgressSinceMs ?: snapshot.nowMs)
        if (snapshot.screen == ScreenExpectation.MENU_OR_MATCHING &&
            (!recoverMenuOrMatchingNoProgress || elapsed < noProgressTimeoutMs)
        ) {
            return decision(RecoveryAction.WAIT_EXPECTED, "visible-menu-or-matchmaking", snapshot.nowMs)
        }
        if (snapshot.screen == ScreenExpectation.MENU_OR_MATCHING &&
            recoverMenuOrMatchingNoProgress
        ) {
            return recoverOrBackoff(
                "menu-or-matchmaking-timeout",
                snapshot.nowMs,
                immediate = restartImmediatelyOnNoProgressTimeout,
            )
        }
        if (snapshot.paddlexInitializing || snapshot.screen == ScreenExpectation.STARTUP) {
            if (elapsed < noProgressTimeoutMs) {
                return decision(RecoveryAction.WAIT_EXPECTED, "expected-startup-or-initialization", snapshot.nowMs)
            }
            return recoverOrBackoff("startup-or-initialization-timeout", snapshot.nowMs)
        }

        if (snapshot.screen == ScreenExpectation.OPPONENT_TURN ||
            snapshot.screen == ScreenExpectation.ANIMATION ||
            snapshot.screen == ScreenExpectation.MULLIGAN
        ) {
            if (recoverExpectedLivePhases && elapsed >= noProgressTimeoutMs) {
                return recoverOrBackoff(
                    "expected-live-match-phase-timeout",
                    snapshot.nowMs,
                    immediate = restartImmediatelyOnNoProgressTimeout,
                )
            }
            return decision(RecoveryAction.WAIT_EXPECTED, "expected-live-match-phase", snapshot.nowMs)
        }
        if (!snapshot.processAlive || snapshot.currentPid == null) {
            return recoverOrBackoff("process-missing", snapshot.nowMs)
        }
        if (!snapshot.windowPresent) {
            return recoverOrBackoff("game-window-missing", snapshot.nowMs)
        }

        if (!snapshot.foregroundMatches &&
            snapshot.foregroundFailureCount >= foregroundFailureThreshold
        ) {
            return recoverOrBackoff("foreground-mismatch-persistent", snapshot.nowMs)
        }

        if (elapsed < noProgressTimeoutMs) {
            return decision(RecoveryAction.WAIT, "below-no-progress-timeout", snapshot.nowMs)
        }

        return when (snapshot.screen) {
            ScreenExpectation.EXTERNAL_MODAL -> recoverOrBackoff(
                "external-modal",
                snapshot.nowMs,
                immediate = restartImmediatelyOnNoProgressTimeout,
            )
            ScreenExpectation.RESULT -> recoverOrBackoff(
                "terminal-result-no-progress",
                snapshot.nowMs,
                immediate = restartImmediatelyOnNoProgressTimeout,
            )
            ScreenExpectation.ACTIVE_GAMEPLAY,
            ScreenExpectation.UNKNOWN,
            -> recoverOrBackoff(
                "authoritative-progress-stalled",
                snapshot.nowMs,
                immediate = restartImmediatelyOnNoProgressTimeout,
            )
            else -> decision(RecoveryAction.WAIT_EXPECTED, "expected-screen", snapshot.nowMs)
        }
    }

    private fun recoverOrBackoff(reason: String, nowMs: Long, immediate: Boolean = false): Decision {
        val nextAttempt = recoveryAttempts + 1
        if (nextAttempt > maxRecoveryAttempts.coerceAtLeast(0)) {
            // Recovery/error handling must not pause the user's session. Re-arm
            // a bounded cycle; the caller keeps recovery alive and the starter
            // chain retains its own capped backoff.
            recoveryAttempts = 0
            noProgressSinceMs = nowMs
            return decision(RecoveryAction.RECOVERY_RETRY_BACKOFF, "$reason-retry-exhausted-rearmed", nowMs, nextAttempt)
        }
        recoveryAttempts = nextAttempt
        val action = when {
            immediate -> RecoveryAction.RESTART
            reason == "external-modal" && nextAttempt == 1 -> RecoveryAction.DISMISS_EXTERNAL_MODAL
            nextAttempt == 1 -> RecoveryAction.REBIND
            else -> RecoveryAction.RESTART
        }
        return decision(action, reason, nowMs, nextAttempt)
    }

    private fun markRecoveryProgress(snapshot: Snapshot, reason: String): Decision {
        baselineFingerprint = fingerprint(snapshot)
        noProgressSinceMs = snapshot.nowMs
        recoveryAttempts = 0
        return decision(RecoveryAction.WAIT, reason, snapshot.nowMs)
    }

    private fun decision(
        action: RecoveryAction,
        reason: String,
        nowMs: Long,
        attempt: Int = recoveryAttempts,
    ): Decision {
        val elapsed = noProgressSinceMs?.let { last -> (nowMs - last).coerceAtLeast(0L) } ?: 0L
        return Decision(action, reason, elapsedNoProgressMs = elapsed, recoveryAttempt = attempt)
    }

    private fun fingerprint(snapshot: Snapshot): String = listOf(
        snapshot.powerLogPath ?: "none",
        snapshot.powerLogPosition,
        snapshot.powerLogLength,
        snapshot.mode,
        snapshot.expectedMode,
        snapshot.screen,
    ).joinToString("|")
}

