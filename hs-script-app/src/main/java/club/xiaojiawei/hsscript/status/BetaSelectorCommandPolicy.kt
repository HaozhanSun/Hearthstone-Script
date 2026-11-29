package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import java.util.concurrent.atomic.AtomicInteger

/**
 * MainController's existing deck listener derives the visible mode from
 * runModes[0]. Reorder only the already-loaded strategy array so an external
 * selector request survives that established consumer contract.
 */
internal object BetaSelectorRuntimeSelectionApplyPolicy {
    fun prioritizeMode(runModes: Array<RunModeEnum>, requestedMode: RunModeEnum) {
        val index = runModes.indexOf(requestedMode)
        require(index >= 0) { "strategy-does-not-support-${requestedMode.name.lowercase()}" }
        if (index == 0) return
        val first = runModes[0]
        runModes[0] = requestedMode
        runModes[index] = first
    }
}

object BetaSelectorCommandPolicy {
    const val MANUAL_TEST_MIN_DURATION_MS = 60_000L
    const val MANUAL_TEST_MAX_DURATION_MS = 30L * 60L * 1000L

    data class Decision(
        val accepted: Boolean,
        val reason: String,
        val strategy: BetaSelectorStrategyDescriptor? = null,
    )

    fun evaluate(
        request: BetaSelectorRequest,
        expectedIdentity: BetaSelectorRuntimeIdentity,
        safeState: BetaSelectorSafeState,
        strategies: Collection<BetaSelectorStrategyDescriptor>,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Decision {
        if (expectedIdentity.channel != "beta" || request.identity.channel != "beta") {
            return Decision(false, "beta-channel-required")
        }
        if (listOf(
                expectedIdentity.version,
                expectedIdentity.buildTimestampPacific,
                expectedIdentity.artifactId,
                expectedIdentity.deploymentId,
            ).any { it.isBlank() || it == "UNKNOWN" }
        ) {
            return Decision(false, "runtime-identity-unavailable")
        }
        if (request.identity != expectedIdentity) {
            return Decision(false, "runtime-identity-mismatch")
        }
        if (request.expiresAtEpochMs <= nowEpochMs) {
            return Decision(false, "request-expired")
        }
        if (request.operation !in BetaSelectorOperation.values) {
            return Decision(false, "unsupported-operation")
        }
        if (request.operation == BetaSelectorOperation.CANCEL_MANUAL_TEST_LEASE) {
            if (request.runMode.isNotBlank() || request.strategyId.isNotBlank()) {
                return Decision(false, "cancel-selection-fields-forbidden")
            }
            if (!safeState.paused) return Decision(false, "paused-required")
            if (safeState.working) return Decision(false, "working")
            if (safeState.gameAlive) return Decision(false, "game-alive")
            if (safeState.currentSessionReady) return Decision(false, "current-game-session")
            if (safeState.inWar) return Decision(false, "active-game")
            if (safeState.activeMatchmaking) return Decision(false, "active-matchmaking")
            return if (safeState.manualTestLeaseActive) {
                Decision(true, "cancel-accepted")
            } else {
                Decision(true, "cancel-already-restored")
            }
        }
        if (request.operation != BetaSelectorOperation.SELECT) {
            return Decision(false, "unsupported-operation")
        }
        if (safeState.manualTestLeaseActive) {
            return Decision(false, "manual-test-lease-active")
        }
        if (request.runMode != BetaSelectorAllowlist.CASUAL_MODE) {
            return Decision(false, "run-mode-not-allowlisted")
        }
        if (request.strategyId !in BetaSelectorAllowlist.strategyIds) {
            return Decision(false, "strategy-not-allowlisted")
        }
        val strategy = strategies.firstOrNull { it.id == request.strategyId }
            ?: return Decision(false, "strategy-not-loaded")
        if (RunModeEnum.CASUAL !in strategy.runModes) {
            return Decision(false, "strategy-does-not-support-casual")
        }
        if (!safeState.paused) return Decision(false, "paused-required", strategy)
        if (safeState.working) return Decision(false, "working")
        if (safeState.gameAlive) return Decision(false, "game-alive")
        if (safeState.currentSessionReady) return Decision(false, "current-game-session")
        if (safeState.inWar) return Decision(false, "active-game")
        if (safeState.activeMatchmaking) return Decision(false, "active-matchmaking")
        val manualTestLeaseExpiry = request.manualTestLeaseExpiresAtEpochMs
        if (manualTestLeaseExpiry != null) {
            if (manualTestLeaseExpiry <= nowEpochMs ||
                manualTestLeaseExpiry < nowEpochMs + MANUAL_TEST_MIN_DURATION_MS ||
                manualTestLeaseExpiry > nowEpochMs + MANUAL_TEST_MAX_DURATION_MS
            ) {
                return Decision(false, "manual-test-lease-duration-invalid", strategy)
            }
        } else if (safeState.scheduleOverrideActive) {
            return Decision(false, "schedule-override-active", strategy)
        }
        return Decision(true, "accepted", strategy)
    }
}

/** Single-flight lease for the request-to-FX handoff. */
internal class BetaSelectorCommandLease {
    private companion object {
        const val QUEUED = 0
        const val APPLYING = 1
        const val COMMITTING = 2
        const val CANCELLED = 3
        const val COMPLETED = 4
    }

    private val state = AtomicInteger(QUEUED)

    fun claim(): Boolean = state.compareAndSet(QUEUED, APPLYING)
    /** Atomically reserves the mutation so timeout cancellation cannot race it. */
    fun beginCommit(): Boolean = state.compareAndSet(APPLYING, COMMITTING)
    fun cancel(): Boolean {
        while (true) {
            return when (state.get()) {
                QUEUED -> if (state.compareAndSet(QUEUED, CANCELLED)) true else continue
                APPLYING -> if (state.compareAndSet(APPLYING, CANCELLED)) true else continue
                else -> false
            }
        }
    }
    fun complete(): Boolean = state.compareAndSet(COMMITTING, COMPLETED)
}

/**
 * Testable command boundary. The production watcher supplies live probes and
 * an FX-thread applier; tests can use deterministic state and an in-memory
 * applier without starting JavaFX or the game.
 */
class BetaSelectorCommandService(
    private val expectedIdentity: () -> BetaSelectorRuntimeIdentity,
    private val safeState: () -> BetaSelectorSafeState,
    private val strategies: () -> Collection<BetaSelectorStrategyDescriptor>,
    private val applySelection: (runMode: RunModeEnum, strategy: BetaSelectorStrategyDescriptor) -> Unit,
    private val readback: () -> BetaSelectorReadback,
    private val beginManualTestLease: (BetaSelectorRequest) -> Unit = {},
    private val cancelManualTestLease: () -> Unit = {},
) {
    fun handle(request: BetaSelectorRequest, beginCommit: () -> Boolean = { true }): BetaSelectorResponse {
        val identity = expectedIdentity()
        val decision = BetaSelectorCommandPolicy.evaluate(request, identity, safeState(), strategies())
        if (!decision.accepted) {
            return response(request.requestId, false, decision.reason, identity)
        }
        // The watcher invalidates this lease when the FX handoff times out.
        // Re-check after all probes but immediately before mutation so a slow
        // process/window probe cannot apply a late selector change.
        if (!beginCommit()) {
            return response(request.requestId, false, "ui-apply-timeout", identity)
        }
        var manualLeaseStarted = false
        return try {
            if (request.operation == BetaSelectorOperation.CANCEL_MANUAL_TEST_LEASE) {
                cancelManualTestLease()
                val after = readback()
                if (after.manualTestLeaseState != BetaSelectorManualLeaseState.NONE) {
                    response(request.requestId, false, "manual-lease-cancel-readback-mismatch", after.identity)
                } else {
                    BetaSelectorResponse(request.requestId, true, "manual-test-lease-cancelled", after)
                }
            } else {
                val strategy = decision.strategy
                    ?: return response(request.requestId, false, "strategy-not-loaded", identity)
                if (request.manualTestLeaseExpiresAtEpochMs != null) {
                    beginManualTestLease(request)
                    manualLeaseStarted = true
                }
                applySelection(RunModeEnum.CASUAL, strategy)
                val after = readback()
                val leaseMatches = request.manualTestLeaseExpiresAtEpochMs == null ||
                    after.manualTestLeaseState == BetaSelectorManualLeaseState.ACTIVE &&
                    after.manualTestLeaseExpiresAtEpochMs == request.manualTestLeaseExpiresAtEpochMs
                if (!leaseMatches || after.identity != identity ||
                    after.runMode != RunModeEnum.CASUAL.name ||
                    after.strategyId != strategy.id ||
                    after.state != RuntimeSelectionState.USER_DEFAULT.name
                ) {
                    if (manualLeaseStarted) runCatching { cancelManualTestLease() }
                    response(request.requestId, false, "readback-mismatch", after.identity)
                } else {
                    BetaSelectorResponse(request.requestId, true, "accepted", after)
                }
            }
        } catch (_: Throwable) {
            if (manualLeaseStarted) runCatching { cancelManualTestLease() }
            response(request.requestId, false, "apply-failed", identity)
        }
    }

    private fun response(
        requestId: String,
        accepted: Boolean,
        reason: String,
        identity: BetaSelectorRuntimeIdentity,
    ): BetaSelectorResponse = BetaSelectorResponse(
        requestId = requestId,
        accepted = accepted,
        reason = reason,
        readback = BetaSelectorReadback(
            identity = identity,
            runMode = null,
            strategyId = null,
            strategyName = null,
            state = RuntimeSelectionState.USER_DEFAULT.name,
            manualTestLeaseState = BetaSelectorManualLeaseState.NONE,
        ),
    )
}
