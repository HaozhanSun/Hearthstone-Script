package club.xiaojiawei.hsscript.status

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Deployment IDs are "jar|hash16" in the manifest/marker/launcher, but the
 * app sanitized the separator to "_" in guardian-state.json. Normalize the
 * separator on both sides; jar name and hash must still match exactly.
 */
internal object DeploymentIdentity {
    fun normalize(deploymentId: String?): String = deploymentId.orEmpty().replace('|', '_')

    fun matches(left: String?, right: String?): Boolean {
        val normalizedLeft = normalize(left)
        return normalizedLeft.isNotEmpty() && normalizedLeft == normalize(right)
    }
}

/** Reads the launcher's atomic heartbeat and rejects foreign, stale, or non-running sessions. */
internal object GuardianRunStateReader {
    const val MAX_HEARTBEAT_AGE_MS = 30_000L

    data class Snapshot(
        val identityMatches: Boolean,
        val intent: String,
        val working: Boolean,
        val paused: Boolean,
        val heartbeatAgeMs: Long,
    )

    fun read(
        path: Path,
        expectedPid: Long,
        expectedStartTime: Instant,
        expectedDeploymentId: String,
        now: Instant = Instant.now(),
    ): Snapshot? = runCatching {
        val root = Json.parseToJsonElement(Files.readString(path)).jsonObject
        val pid = root["pid"]?.jsonPrimitive?.longOrNull ?: return null
        val processStart = root["processStartTimeUtc"]?.jsonPrimitive?.contentOrNull ?: return null
        val deploymentId = root["deploymentId"]?.jsonPrimitive?.contentOrNull ?: return null
        val heartbeatText = root["heartbeatAtUtc"]?.jsonPrimitive?.contentOrNull ?: return null
        val heartbeat = Instant.parse(heartbeatText)
        val identityMatches = pid == expectedPid &&
            runCatching { Instant.parse(processStart).equals(expectedStartTime) }.getOrDefault(false) &&
            DeploymentIdentity.matches(deploymentId, expectedDeploymentId)
        Snapshot(
            identityMatches = identityMatches,
            intent = root["intent"]?.jsonPrimitive?.contentOrNull ?: "UNKNOWN",
            working = root["working"]?.jsonPrimitive?.booleanOrNull ?: false,
            paused = root["paused"]?.jsonPrimitive?.booleanOrNull ?: true,
            heartbeatAgeMs = Duration.between(heartbeat, now).toMillis(),
        )
    }.getOrNull()
}

/** Pure policy for restoring Hearthstone through the existing in-process starter chain. */
internal object LiveMissingGameRecoveryPolicy {
    const val MISSING_GAME_GRACE_MS = 120_000L
    const val RETRY_COOLDOWN_MS = 60_000L
    /** Existing non-Beta retry budget; preserve it for Release Candidate and other callers. */
    const val MAX_STARTER_CHAIN_ATTEMPTS = 3
    /** Beta-only budget: one restart per verified missing-client generation. */
    const val BETA_MAX_STARTER_CHAIN_ATTEMPTS = 1

    enum class Decision {
        WAIT_UNVERIFIED,
        WAIT_NOT_RUNNING,
        WAIT_PAUSED,
        WAIT_ACTIVE_OR_TERMINAL,
        WAIT_STARTUP_CHAIN,
        WAIT_MISSING_GAME_GRACE,
        WAIT_RETRY_COOLDOWN,
        START_CONFIGURED_STARTER_CHAIN,
        EXHAUSTED,
    }

    /** A verified finished match with no client or active queue cannot retain the UI-cleanup dispatch fence. */
    fun shouldReleaseTerminalCleanupFence(
        terminalCleanupPending: Boolean,
        gameAlive: Boolean,
        activeGame: Boolean,
        activeMatchmaking: Boolean,
        authoritativeTerminalProof: Boolean,
    ): Boolean = terminalCleanupPending && !gameAlive && !activeGame && !activeMatchmaking &&
        authoritativeTerminalProof

    /**
     * A process-owned phase/screen latch cannot prove an active game once the
     * exact process is absent. An already accepted terminal-cleanup capability
     * resolves those stale latches; otherwise keep waiting for fresh proof.
     */
    fun shouldWaitForMissingGameEvidence(
        gameAlive: Boolean,
        activeGame: Boolean,
        activeMatchmaking: Boolean,
        terminalState: Boolean,
        recentMatchmakingIntent: Boolean,
        authoritativeTerminalProof: Boolean,
    ): Boolean = !gameAlive && !authoritativeTerminalProof &&
        (activeGame || activeMatchmaking || terminalState || recentMatchmakingIntent)

    /** REPLACE_CARD is an active-game fence except when complete proof makes it stale terminal state. */
    fun mayRecoverPastReplaceCard(phaseIsReplaceCard: Boolean, authoritativeTerminalProof: Boolean): Boolean =
        !phaseIsReplaceCard || authoritativeTerminalProof

    /**
     * A normal startup transport may create the Hearthstone process before the
     * client has produced its first current-session Power.log bytes. Keep the
     * Beta deadline baseline during that pre-session interval, but never retain
     * it once active-game, queue, terminal, or non-empty current-session proof
     * exists.
     */
    fun shouldRetainArmedPreSessionDeadline(
        exactBetaChannel: Boolean,
        state: State,
        gameProcessAlive: Boolean,
        currentSessionPowerLog: Boolean,
        powerLogLength: Long,
        activeGame: Boolean,
        activeMatchmaking: Boolean,
        terminalState: Boolean,
        authoritativeTerminalProof: Boolean,
    ): Boolean = exactBetaChannel && gameProcessAlive && state.missingSinceMs > 0L &&
        !activeGame && !activeMatchmaking && !terminalState && !authoritativeTerminalProof &&
        (!currentSessionPowerLog || powerLogLength <= 0L)

    data class State(
        val missingSinceMs: Long = 0L,
        val attempts: Int = 0,
        val lastAttemptAtMs: Long = 0L,
        /** The first handoff after a restart starts a new generation; it is not another restart attempt. */
        val initialHandoffPending: Boolean = false,
    )

    data class Evidence(
        val identityMatches: Boolean,
        val heartbeatAgeMs: Long,
        val runningIntent: Boolean,
        val working: Boolean,
        val paused: Boolean,
        val gameAlive: Boolean,
        val activeGame: Boolean,
        val activeMatchmaking: Boolean,
        val terminalState: Boolean,
        val startupChainActive: Boolean,
        val nowMs: Long,
        val authoritativeTerminalProof: Boolean = false,
        val recentMatchmakingIntent: Boolean = false,
        /** Fresh visual queue proof remains authoritative briefly even if PID enumeration misses. */
        val freshMatchmakingVisual: Boolean = false,
    )

    data class Evaluation(val state: State, val decision: Decision)

    fun evaluate(
        state: State,
        evidence: Evidence,
        maxStarterChainAttempts: Int = MAX_STARTER_CHAIN_ATTEMPTS,
        /** Exact Beta only: bound startup activity by the missing-client grace. */
        allowStartupChainRecoveryAfterMissingGrace: Boolean = false,
    ): Evaluation {
        if (!evidence.identityMatches || evidence.heartbeatAgeMs !in 0..GuardianRunStateReader.MAX_HEARTBEAT_AGE_MS) {
            return Evaluation(State(), Decision.WAIT_UNVERIFIED)
        }
        if (!evidence.runningIntent || !evidence.working) return Evaluation(State(), Decision.WAIT_NOT_RUNNING)
        if (evidence.paused) return Evaluation(State(), Decision.WAIT_PAUSED)
        // Queue/game latches describe an existing client session. When the
        // exact client process is absent they can be stale; after the bounded
        // missing-process grace the configured starter chain is safe because
        // it launches a client and never terminates or cancels a live queue.
        if (evidence.gameAlive) {
            return Evaluation(State(), Decision.WAIT_ACTIVE_OR_TERMINAL)
        }
        val missingSince = state.missingSinceMs.takeIf { it > 0L } ?: evidence.nowMs
        val activeState = state.copy(missingSinceMs = missingSince)
        val missingForMs = evidence.nowMs - missingSince
        // A fresh visual search observation remains authoritative through its
        // short TTL even if process enumeration briefly misses the client.
        // Unlike click intent, this evidence expires, so a truly absent client
        // still reaches the bounded missing-game recovery path.
        if (evidence.freshMatchmakingVisual) {
            return Evaluation(activeState, Decision.WAIT_ACTIVE_OR_TERMINAL)
        }
        if (evidence.startupChainActive && !allowStartupChainRecoveryAfterMissingGrace) {
            return Evaluation(activeState, Decision.WAIT_STARTUP_CHAIN)
        }
        if (missingForMs < MISSING_GAME_GRACE_MS) {
            if (evidence.startupChainActive) return Evaluation(activeState, Decision.WAIT_STARTUP_CHAIN)
            return Evaluation(activeState, Decision.WAIT_MISSING_GAME_GRACE)
        }
        // Startup handoff activity is initiation evidence, not proof that a
        // client will appear. Once the independent 120s no-client grace has
        // elapsed, the already-authorized missing-game path must be allowed to
        // run even if the starter keeps retrying. Otherwise each retry can
        // recreate startupChainActive and defer recovery until the tracker's
        // much longer continuous-activity cap.
        if (activeState.lastAttemptAtMs > 0L &&
            evidence.nowMs - activeState.lastAttemptAtMs < RETRY_COOLDOWN_MS
        ) {
            return Evaluation(activeState, Decision.WAIT_RETRY_COOLDOWN)
        }
        if (activeState.attempts >= maxStarterChainAttempts) {
            return Evaluation(activeState, Decision.EXHAUSTED)
        }
        return Evaluation(activeState, Decision.START_CONFIGURED_STARTER_CHAIN)
    }

    fun recordDispatch(state: State, nowMs: Long): State = state.copy(
        missingSinceMs = state.missingSinceMs.takeIf { it > 0L } ?: nowMs,
        attempts = state.attempts + 1,
        lastAttemptAtMs = nowMs,
    )
}

/** Pure lifecycle accounting seam used by the BetaScreenRecoveryService callbacks. */
internal object BetaMissingGameGenerationAccounting {
    data class ForcedRestartResult(
        val state: LiveMissingGameRecoveryPolicy.State,
        val accepted: Boolean,
    )

    fun markStartupRequested(exactBetaChannel: Boolean): LiveMissingGameRecoveryPolicy.State =
        LiveMissingGameRecoveryPolicy.State(initialHandoffPending = exactBetaChannel)

    fun acceptHandoff(
        state: LiveMissingGameRecoveryPolicy.State,
        nowMs: Long,
    ): LiveMissingGameRecoveryPolicy.State = state.copy(
        // The first transport is the authoritative baseline for this
        // generation. A monitor can observe the missing process before the
        // transport callback arrives; retaining that earlier timestamp would
        // make the deadline callback reject itself because it compares the
        // generation baseline with the handoff timestamp. Later handoffs in
        // the same generation must retain the original baseline.
        missingSinceMs = if (state.initialHandoffPending) {
            nowMs
        } else {
            state.missingSinceMs.takeIf { it > 0L } ?: nowMs
        },
        initialHandoffPending = false,
    )

    fun recordForcedRestart(
        state: LiveMissingGameRecoveryPolicy.State,
        nowMs: Long,
    ): ForcedRestartResult = if (
        state.attempts >= LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS
    ) {
        ForcedRestartResult(state = state, accepted = false)
    } else {
        ForcedRestartResult(
            state = LiveMissingGameRecoveryPolicy.recordDispatch(state, nowMs),
            accepted = true,
        )
    }
}

/** Side-effect boundary so tests can distinguish a policy decision from starter-chain dispatch. */
internal object LiveMissingGameRecoveryDispatch {
    enum class Result { NO_ACTION, BLOCKED, STARTER_CHAIN_DISPATCHED }

    /**
     * Production missing-client restart boundary. The caller must perform
     * the exact Beta/guardian/process/pause/queue checks immediately before
     * invoking this seam; this method only sequences the already-authorized
     * mode reset and configured starter chain.
     */
    fun restartToStartup(
        decision: LiveMissingGameRecoveryPolicy.Decision,
        stillAuthorized: () -> Boolean,
        recoverModeToStartup: () -> Unit,
        startConfiguredStarterChain: () -> Unit,
        recoverModeBeforeStarterChain: Boolean = true,
    ): Result {
        if (decision != LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN) {
            return Result.NO_ACTION
        }
        if (!stillAuthorized()) return Result.BLOCKED
        if (recoverModeBeforeStarterChain) {
            recoverModeToStartup()
            if (!stillAuthorized()) return Result.BLOCKED
        }
        startConfiguredStarterChain()
        return Result.STARTER_CHAIN_DISPATCHED
    }

    fun dispatch(
        decision: LiveMissingGameRecoveryPolicy.Decision,
        stillAuthorized: () -> Boolean,
        recoverModeToStartup: () -> Unit,
        startConfiguredStarterChain: () -> Unit,
    ): Result = restartToStartup(
        decision = decision,
        stillAuthorized = stillAuthorized,
        recoverModeToStartup = recoverModeToStartup,
        startConfiguredStarterChain = startConfiguredStarterChain,
    )
}
