package club.xiaojiawei.hsscript.status

/**
 * Pure policy for a Beta client that repeatedly presents the same positively
 * identified blocked screen. It deliberately has no idle-time input: a fresh,
 * foreground-authorized capture must keep proving the same screen.
 */
internal class BetaCandidateScreenWatchdog(
    private val stableThresholdMs: Long = DEFAULT_STABLE_THRESHOLD_MS,
    private val repeatBackoffMs: Long = DEFAULT_REPEAT_BACKOFF_MS,
    private val maxRestartsPerIdentity: Int = DEFAULT_MAX_RESTARTS_PER_IDENTITY,
) {

    enum class Action {
        WAIT,
        RESET_IDENTITY,
        WAIT_UNCERTAIN,
        DEFER_NOT_WORKING,
        DEFER_MANUAL_PAUSE,
        DEFER_ACTIVE_GAME,
        DEFER_MULLIGAN,
        DEFER_TERMINAL,
        DEFER_ACTIVE_MATCHMAKING,
        RESTART_STUCK_MATCHMAKING,
        DEFER_HEALTHY_SCREEN,
        RESTART,
        BACKOFF,
        REARM,
        EXHAUSTED,
    }

    data class Snapshot(
        val nowMs: Long,
        val screen: String?,
        val dialogScreen: String? = null,
        val visualModalConfirmed: Boolean = false,
        val visualModalFingerprint: Long? = null,
        val confidence: Int,
        val captureConfirmed: Boolean,
        val foregroundConfirmed: Boolean,
        val pid: Long?,
        val hwnd: String?,
        val foregroundIdentity: String? = hwnd,
        val working: Boolean,
        val paused: Boolean,
        val inWar: Boolean,
        val mulligan: Boolean,
        /** A rank-9/5 mandatory surrender is pending; this permits only the
         *  no-live-game mulligan recovery path.  It never overrides inWar. */
        val mandatoryRankSurrenderPending: Boolean = false,
        val terminal: Boolean,
        /** Current Power.log/session proof is required before restarting a result page. */
        val currentSessionReady: Boolean = false,
        /** False when the fresh frame or lifecycle evidence says a queue is active. */
        val noActiveMatchmakingEvidence: Boolean = false,
        /** A no-session constructed hub/deck frame may be the stalled startup candidate. */
        val allowHealthyScreenRecovery: Boolean = false,
        /** True when this probe returned no usable screen observation at all. */
        val observationMissing: Boolean = false,
        /** A prior authorized positive frame still identifies this same candidate. */
        val staleObservationAvailable: Boolean = false,
        /** The exact promo overlay may span several OCR/focus monitor ticks. */
        val allowExtendedMissingObservationGrace: Boolean = false,
        /** Earliest accepted Start/queue evidence for this client episode. */
        val episodeAnchorMs: Long? = null,
        val episodeAnchorPid: Long? = null,
        val episodeAnchorHwnd: String? = null,
    )

    data class Decision(
        val action: Action,
        val reason: String,
        val stableForMs: Long,
        val positiveObservations: Int,
        val restartCount: Int,
    )

    private data class Identity(
        val screen: String,
        val pid: Long,
        val hwnd: String,
        val foregroundIdentity: String,
    )

    private var identity: Identity? = null
    private var stableSinceMs: Long? = null
    private var lastObservationAtMs: Long? = null
    private var positiveObservations = 0
    private var restartCount = 0
    private var lastRestartAtMs: Long? = null
    private var exhausted = false
    private var requireFreshBaseline = false
    private var missingObservationSinceMs: Long? = null
    private var matchmakingIdentity: Identity? = null
    private var matchmakingStableSinceMs: Long? = null
    private var matchmakingPositiveObservations = 0
    private var matchmakingRestartCount = 0
    private var matchmakingLastRestartAtMs: Long? = null

    fun reset() {
        identity = null
        stableSinceMs = null
        lastObservationAtMs = null
        positiveObservations = 0
        restartCount = 0
        lastRestartAtMs = null
        exhausted = false
        requireFreshBaseline = false
        missingObservationSinceMs = null
        resetMatchmakingEpisode()
    }

    fun observe(snapshot: Snapshot): Decision {
        val exactMandatoryMulliganScreen = snapshot.mandatoryRankSurrenderPending &&
            snapshot.mulligan && snapshot.screen?.equals("MULLIGAN", ignoreCase = true) == true
        // Manual pause is a hard dispatch fence, but it must not erase a
        // positively identified episode.  Preserve its identity/timer so a
        // later explicit resume can finish the already-earned bounded wait;
        // contradictory screen/PID/HWND/queue evidence still resets below.
        if (snapshot.paused) return deferManualPause(snapshot)
        if (!snapshot.working) return deferWithoutEvidence(snapshot, Action.DEFER_NOT_WORKING, "worker-not-working")
        if (snapshot.observationMissing) {
            return deferMissingObservation(snapshot)
        }

        // An authoritative active war remains the strongest fence, even when
        // a stale queue visual is still present in the same observation.
        // Only a non-war MATCHMAKING frame may enter the bounded queue
        // episode; this keeps the existing live-game safety contract intact.
        if (snapshot.inWar && snapshot.screen?.equals("MATCHMAKING", ignoreCase = true) == true) {
            resetMatchmakingEpisode()
            return deferProgress(Action.DEFER_ACTIVE_GAME, "active-game")
        }

        // Preserve the established queue fence for every non-search frame.
        // Only an exact, positively captured MATCHMAKING frame gets the new
        // bounded queue episode clock. This check intentionally precedes the
        // ordinary live-game/result branches: a fresh non-war queue visual
        // remains a hard fence while stale session latches are reconciled.
        if (!snapshot.noActiveMatchmakingEvidence) {
            if (snapshot.screen?.equals("MATCHMAKING", ignoreCase = true) == true) {
                return observeMatchmaking(snapshot)
            }
            resetMatchmakingEpisode()
            return deferProgress(Action.DEFER_ACTIVE_MATCHMAKING, "active-matchmaking-evidence")
        }

        // A mandatory rank surrender is the one bounded exception to the
        // ordinary live-game fence: if the exact current frame is Mulligan,
        // the surrender barrier is pending, and queue evidence is absent, the
        // user-authorized two-minute Beta restart may abandon this invalid
        // test game. Normal gameplay remains fenced.
        if (snapshot.inWar && !exactMandatoryMulliganScreen) {
            return deferProgress(Action.DEFER_ACTIVE_GAME, "active-game")
        }
        if (snapshot.mulligan && !exactMandatoryMulliganScreen) {
            return deferProgress(Action.DEFER_MULLIGAN, "mulligan")
        }
        val screen = snapshot.screen?.takeIf { it.isNotBlank() }
        val dialog = snapshot.dialogScreen?.takeIf { it.isNotBlank() }
        val terminalScreen = isTerminalScreen(screen)
        resetMatchmakingEpisode()
        if (terminalScreen) {
            // A visible result page is a safe restart candidate only when the
            // current process/session has authoritative terminal proof. This
            // keeps a stale result-looking frame from interrupting a live game.
            if (!snapshot.currentSessionReady || !snapshot.terminal) {
                return deferProgress(Action.DEFER_TERMINAL, "terminal-proof-missing")
            }
        } else if (snapshot.terminal) {
            return deferProgress(Action.DEFER_TERMINAL, "terminal-state")
        }
        val modalFingerprint = snapshot.visualModalFingerprint
            ?.takeIf { snapshot.visualModalConfirmed }
            ?.let { java.lang.Long.toUnsignedString(it, 16) }
        val visualModal = modalFingerprint?.let { fingerprint ->
            if (screen?.equals("UNKNOWN", ignoreCase = true) == true) "VISUAL_MODAL:$fingerprint" else null
        }
        val positiveVisualModal = visualModal != null
        if (!snapshot.captureConfirmed || !snapshot.foregroundConfirmed ||
            snapshot.pid == null || snapshot.pid <= 0L || snapshot.hwnd.isNullOrBlank() ||
            snapshot.foregroundIdentity.isNullOrBlank() ||
            (snapshot.confidence < MIN_POSITIVE_CONFIDENCE && !positiveVisualModal) ||
            screen == null ||
            (screen.equals("UNKNOWN", ignoreCase = true) && visualModal == null) ||
            dialog?.equals("UNKNOWN", ignoreCase = true) == true
        ) {
            return deferWithoutEvidence(snapshot, Action.WAIT_UNCERTAIN, "capture-or-ocr-uncertain")
        }

        // A recognized dialog is the topmost candidate. Never allow an
        // actionable underlay such as DECK_SELECTION to hide it.
        val candidateScreen = dialog?.let { dialogName ->
            "DIALOG:$dialogName${modalFingerprint?.let { fingerprint -> ":$fingerprint" }.orEmpty()}"
        } ?: visualModal ?: screen!!
        if (dialog == null && visualModal == null && isHealthyScreen(screen) &&
            !(snapshot.allowHealthyScreenRecovery && !snapshot.currentSessionReady)
        ) {
            return deferProgress(Action.DEFER_HEALTHY_SCREEN, "healthy-screen")
        }

        val currentIdentity = Identity(
            screen = candidateScreen,
            pid = snapshot.pid,
            hwnd = snapshot.hwnd,
            foregroundIdentity = snapshot.foregroundIdentity,
        )
        val previousIdentity = identity
        val semanticIdentityChanged = previousIdentity?.screen != currentIdentity.screen
        val timeWentBackwards = lastObservationAtMs != null && snapshot.nowMs < lastObservationAtMs!!
        val missingSince = missingObservationSinceMs
        if (missingSince != null) {
            val gapMs = snapshot.nowMs - missingSince
            missingObservationSinceMs = null
            if (gapMs > MAX_MISSING_OBSERVATION_GAP_MS || previousIdentity != currentIdentity) {
                identity = currentIdentity
                stableSinceMs = snapshot.nowMs
                lastObservationAtMs = snapshot.nowMs
                positiveObservations = 1
                requireFreshBaseline = false
                return decision(
                    Action.RESET_IDENTITY,
                    if (gapMs > MAX_MISSING_OBSERVATION_GAP_MS) {
                        "missing-observation-gap-expired"
                    } else {
                        "missing-observation-identity-changed"
                    },
                    0L,
                )
            }
        }
        if (semanticIdentityChanged || timeWentBackwards) {
            identity = currentIdentity
            stableSinceMs = episodeBaseline(snapshot)
            lastObservationAtMs = snapshot.nowMs
            positiveObservations = 1
            if (previousIdentity == null) {
                restartCount = 0
                lastRestartAtMs = null
                exhausted = false
            }
            requireFreshBaseline = false
            return decision(
                Action.RESET_IDENTITY,
                if (previousIdentity == null) {
                    "candidate-identity-baseline"
                } else {
                    "candidate-blocked-baseline-preserving-budget"
                },
                0L,
            )
        }

        if (previousIdentity != currentIdentity || requireFreshBaseline) {
            identity = currentIdentity
            stableSinceMs = if (requireFreshBaseline) snapshot.nowMs else episodeBaseline(snapshot)
            lastObservationAtMs = snapshot.nowMs
            positiveObservations = 1
            requireFreshBaseline = false
            return decision(Action.RESET_IDENTITY, "candidate-runtime-baseline-preserving-budget", 0L)
        }

        positiveObservations++
        lastObservationAtMs = snapshot.nowMs
        val stableForMs = (snapshot.nowMs - (stableSinceMs ?: snapshot.nowMs)).coerceAtLeast(0L)
        val lastRestart = lastRestartAtMs
        if (lastRestart != null && snapshot.nowMs - lastRestart < repeatBackoffMs) {
            return decision(Action.BACKOFF, "bounded-repeat-backoff", stableForMs)
        }
        if (lastRestart != null) {
            stableSinceMs = snapshot.nowMs
            positiveObservations = 1
            lastRestartAtMs = null
            return decision(Action.REARM, "repeat-backoff-expired", 0L)
        }
        if (exhausted || restartCount >= maxRestartsPerIdentity.coerceAtLeast(1)) {
            exhausted = true
            return decision(Action.EXHAUSTED, "restart-budget-exhausted-manual-attention-required", stableForMs)
        }
        if (positiveObservations < MIN_POSITIVE_OBSERVATIONS || stableForMs < stableThresholdMs) {
            return decision(Action.WAIT, "candidate-stable-below-threshold", stableForMs)
        }

        restartCount++
        lastRestartAtMs = snapshot.nowMs
        return decision(Action.RESTART, "candidate-stable-threshold-reached", stableForMs)
    }

    private fun deferProgress(action: Action, reason: String): Decision {
        reset()
        return Decision(action, reason, stableForMs = 0L, positiveObservations = 0, restartCount = 0)
    }

    /**
     * A fresh exact search screen remains a safety fence against duplicate
     * Start input, but it is not proof that matchmaking is making progress.
     * Keep a separate semantic episode clock so a repeated MATCHMAKING frame
     * can reach the bounded Beta restart without weakening the ordinary queue
     * input gate.  Only a screen/PID/HWND identity change starts a new clock.
     */
    private fun observeMatchmaking(snapshot: Snapshot): Decision {
        val screen = snapshot.screen?.uppercase()
        if (screen != "MATCHMAKING" || !snapshot.captureConfirmed ||
            !snapshot.foregroundConfirmed || snapshot.pid == null || snapshot.pid <= 0L ||
            snapshot.hwnd.isNullOrBlank() || snapshot.foregroundIdentity.isNullOrBlank() ||
            snapshot.confidence < MIN_POSITIVE_CONFIDENCE
        ) {
            resetMatchmakingEpisode()
            return Decision(Action.DEFER_ACTIVE_MATCHMAKING, "active-matchmaking-evidence", 0L, 0, 0)
        }
        // A real non-war MATCHMAKING frame remains the queue fence even when
        // stale lifecycle data says a prior session is current. The final
        // dispatch fence still rejects contradictory live-session states;
        // an authoritative in-war frame was handled above.
        if (snapshot.currentSessionReady || snapshot.terminal) {
            resetMatchmakingEpisode()
            return Decision(Action.DEFER_ACTIVE_MATCHMAKING, "active-matchmaking-evidence", 0L, 0, 0)
        }

        val currentIdentity = Identity(
            screen = "MATCHMAKING",
            pid = snapshot.pid,
            hwnd = snapshot.hwnd,
            foregroundIdentity = snapshot.foregroundIdentity,
        )
        if (matchmakingIdentity != currentIdentity || matchmakingStableSinceMs == null) {
            if (matchmakingIdentity != null && matchmakingIdentity != currentIdentity) {
                // Keep observability scoped to the exact PID/HWND foreground
                // identity, not to the whole process run. The queue retry
                // itself is rate-limited rather than permanently capped.
                matchmakingRestartCount = 0
            }
            matchmakingIdentity = currentIdentity
            matchmakingStableSinceMs = episodeBaseline(snapshot)
            matchmakingPositiveObservations = 1
            matchmakingLastRestartAtMs = null
            return queueDecision(Action.WAIT, "matchmaking-episode-baseline", 0L)
        }

        matchmakingPositiveObservations++
        val stableForMs = (snapshot.nowMs - requireNotNull(matchmakingStableSinceMs)).coerceAtLeast(0L)
        val lastRestart = matchmakingLastRestartAtMs
        if (lastRestart != null) {
            if (snapshot.nowMs - lastRestart < DEFAULT_REPEAT_BACKOFF_MS) {
                return queueDecision(Action.BACKOFF, "matchmaking-repeat-backoff", stableForMs)
            }
            matchmakingStableSinceMs = snapshot.nowMs
            matchmakingPositiveObservations = 1
            matchmakingLastRestartAtMs = null
            return queueDecision(Action.REARM, "matchmaking-repeat-backoff-expired", 0L)
        }
        // A positively re-observed MATCHMAKING PID/HWND is still the same
        // stuck client even when Core was suppressed or the close callback
        // failed to produce a new process. Do not permanently exhaust this
        // queue path after two attempts: retain the two-minute repeat
        // backoff above, then give the final Beta fence another opportunity.
        // The generic candidate/modal path keeps its separate bounded budget.
        if (matchmakingPositiveObservations < MIN_POSITIVE_OBSERVATIONS ||
            stableForMs < DEFAULT_STABLE_THRESHOLD_MS
        ) {
            return queueDecision(Action.WAIT, "matchmaking-stable-below-threshold", stableForMs)
        }
        matchmakingRestartCount++
        matchmakingLastRestartAtMs = snapshot.nowMs
        return queueDecision(Action.RESTART_STUCK_MATCHMAKING, "matchmaking-stable-threshold-reached", stableForMs)
    }

    internal fun resetMatchmakingEpisodeForTest() = resetMatchmakingEpisode()

    private fun resetMatchmakingEpisode() {
        matchmakingIdentity = null
        matchmakingStableSinceMs = null
        matchmakingPositiveObservations = 0
        matchmakingRestartCount = 0
        matchmakingLastRestartAtMs = null
    }

    private fun episodeBaseline(snapshot: Snapshot): Long {
        val anchor = snapshot.episodeAnchorMs ?: return snapshot.nowMs
        if (anchor > snapshot.nowMs) return snapshot.nowMs
        if (snapshot.episodeAnchorPid != null && snapshot.episodeAnchorPid != snapshot.pid) {
            return snapshot.nowMs
        }
        if (snapshot.episodeAnchorHwnd != null && snapshot.episodeAnchorHwnd != snapshot.hwnd) {
            return snapshot.nowMs
        }
        return anchor
    }

    private fun queueDecision(action: Action, reason: String, stableForMs: Long): Decision = Decision(
        action = action,
        reason = reason,
        stableForMs = stableForMs,
        positiveObservations = matchmakingPositiveObservations,
        restartCount = matchmakingRestartCount,
    )

    /** Preserve the semantic restart budget, but require a fresh positive baseline before aging again. */
    private fun deferWithoutEvidence(snapshot: Snapshot, action: Action, reason: String): Decision {
        if (identity != null) {
            stableSinceMs = snapshot.nowMs
            lastObservationAtMs = snapshot.nowMs
            positiveObservations = 0
            requireFreshBaseline = true
        }
        return Decision(
            action = action,
            reason = reason,
            stableForMs = 0L,
            positiveObservations = positiveObservations,
            restartCount = restartCount,
        )
    }

    private fun deferManualPause(snapshot: Snapshot): Decision = Decision(
        action = Action.DEFER_MANUAL_PAUSE,
        reason = "manual-pause",
        stableForMs = (snapshot.nowMs - (stableSinceMs ?: snapshot.nowMs)).coerceAtLeast(0L),
        positiveObservations = positiveObservations,
        restartCount = restartCount,
    )

    /** A brief null capture is uncertainty, not queue evidence; retain one bounded episode gap. */
    private fun deferMissingObservation(snapshot: Snapshot): Decision {
        val firstMissing = missingObservationSinceMs == null
        if (firstMissing) missingObservationSinceMs = snapshot.nowMs
        val gapMs = (snapshot.nowMs - (missingObservationSinceMs ?: snapshot.nowMs)).coerceAtLeast(0L)
        val stableForMs = (snapshot.nowMs - (stableSinceMs ?: snapshot.nowMs)).coerceAtLeast(0L)
        val lastRestart = lastRestartAtMs
        if (lastRestart != null && snapshot.nowMs - lastRestart < repeatBackoffMs) {
            return decision(Action.BACKOFF, "bounded-repeat-backoff", stableForMs)
        }
        if (lastRestart != null) {
            stableSinceMs = snapshot.nowMs
            positiveObservations = 1
            lastRestartAtMs = null
            return decision(Action.REARM, "repeat-backoff-expired", 0L)
        }
        if (snapshot.staleObservationAvailable &&
            stableForMs >= stableThresholdMs &&
            positiveObservations >= MIN_POSITIVE_OBSERVATIONS &&
            snapshot.noActiveMatchmakingEvidence &&
            !snapshot.currentSessionReady &&
            !snapshot.inWar &&
            !snapshot.mulligan &&
            !snapshot.terminal &&
            snapshot.working &&
            !snapshot.paused &&
            !exhausted && restartCount < maxRestartsPerIdentity.coerceAtLeast(1)
        ) {
            restartCount++
            lastRestartAtMs = snapshot.nowMs
            return Decision(
                action = Action.RESTART,
                reason = "candidate-stable-threshold-reached-from-missing-capture",
                stableForMs = stableForMs,
                positiveObservations = positiveObservations,
                restartCount = restartCount,
            )
        }
        if (gapMs > maxMissingObservationGapMs(snapshot)) {
            stableSinceMs = snapshot.nowMs
            positiveObservations = 0
            requireFreshBaseline = true
        }
        lastObservationAtMs = snapshot.nowMs
        return Decision(
            action = Action.WAIT_UNCERTAIN,
            reason = if (gapMs > maxMissingObservationGapMs(snapshot)) {
                "observation-missing-gap-expired"
            } else {
                "observation-missing"
            },
            stableForMs = (snapshot.nowMs - (stableSinceMs ?: snapshot.nowMs)).coerceAtLeast(0L),
            positiveObservations = positiveObservations,
            restartCount = restartCount,
        )
    }

    private fun decision(action: Action, reason: String, nowMs: Long): Decision = Decision(
        action = action,
        reason = reason,
        stableForMs = nowMs,
        positiveObservations = positiveObservations,
        restartCount = restartCount,
    )

    private fun isHealthyScreen(screen: String): Boolean = screen.uppercase() in HEALTHY_SCREENS

    private fun isTerminalScreen(screen: String?): Boolean = screen?.uppercase() in TERMINAL_SCREENS

    companion object {
        const val DEFAULT_STABLE_THRESHOLD_MS = 120_000L
        const val DEFAULT_REPEAT_BACKOFF_MS = 120_000L
        /** Generic blocked-candidate budget; exact MATCHMAKING uses repeat backoff instead. */
        const val DEFAULT_MAX_RESTARTS_PER_IDENTITY = 2
        /** Default grace is one monitor tick beyond the 120-second threshold. */
        const val MAX_MISSING_OBSERVATION_GAP_MS = DEFAULT_STABLE_THRESHOLD_MS + 10_000L
        /** Only exact Event Quest visual proofs may use the longer focus/OCR grace. */
        const val EXTENDED_EVENT_QUEST_MISSING_OBSERVATION_GAP_MS = DEFAULT_STABLE_THRESHOLD_MS * 2L
        const val MIN_POSITIVE_CONFIDENCE = 85
        const val MIN_POSITIVE_OBSERVATIONS = 2

        private val HEALTHY_SCREENS = setOf(
            "HOME",
            "HOME_TASK_OVERLAY",
            "TOURNAMENT",
            "DECK_SELECTION",
            "MATCHMAKING",
            "COLLECTION",
            "GAME_MODE",
            "GAMEPLAY",
            "STARTUP_LAUNCHER",
        )

        private val TERMINAL_SCREENS = setOf(
            "RESULT",
            "RANK_PROGRESS_CONTINUATION",
            // These are post-game season-rank reward stages. They remain
            // terminal-only candidates: a current session and authoritative
            // terminal proof are required before a hard restart is eligible.
            "SEASON_RANK_AWARD",
            "SEASON_RANK_AWARD_CHEST",
            "SEASON_RANK_AWARD_REWARDS",
        )
    }

    private fun maxMissingObservationGapMs(snapshot: Snapshot): Long =
        if (snapshot.allowExtendedMissingObservationGrace) {
            EXTENDED_EVENT_QUEST_MISSING_OBSERVATION_GAP_MS
        } else {
            MAX_MISSING_OBSERVATION_GAP_MS
        }
}
