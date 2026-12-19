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
        if (expectedIdentity.channel !in setOf("stable", "beta", "release-candidate") ||
            request.identity.channel != expectedIdentity.channel) {
            return Decision(false, "channel-identity-mismatch")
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
        if (request.operation == BetaSelectorOperation.SET_ACTIVE_SCHEDULE_RULE_CASUAL) {
            if (request.runMode != BetaSelectorAllowlist.CASUAL_MODE) {
                return Decision(false, "run-mode-not-allowlisted")
            }
            if (request.strategyId !in BetaSelectorAllowlist.strategyIds) {
                return Decision(false, "strategy-not-allowlisted")
            }
            val strategy = strategies.firstOrNull { it.id == request.strategyId }
                ?: return Decision(false, "strategy-not-loaded")
            if (RunModeEnum.CASUAL !in strategy.runModes) {
                return Decision(false, "strategy-does-not-support-casual", strategy)
            }
            if (request.schedulePresetId.isBlank() || request.schedulePresetId.length > 80 ||
                request.scheduleRuleIndex !in 0..31 || request.expectedScheduleRunMode != "WILD" ||
                !request.expectedScheduleStartTime.matches(Regex("(?:[01]\\d|2[0-3]):[0-5]\\d")) ||
                !request.expectedScheduleEndTime.matches(Regex("(?:[01]\\d|2[0-3]):[0-5]\\d")) ||
                request.manualTestLeaseExpiresAtEpochMs != null
            ) {
                return Decision(false, "schedule-update-identity-invalid", strategy)
            }
            if (!safeState.paused) return Decision(false, "paused-required", strategy)
            if (safeState.working) return Decision(false, "working", strategy)
            if (safeState.manualTestLeaseActive) return Decision(false, "manual-test-lease-active", strategy)
            if (safeState.gameAlive) return Decision(false, "game-alive", strategy)
            if (safeState.currentSessionReady) return Decision(false, "current-game-session", strategy)
            if (safeState.inWar) return Decision(false, "active-game", strategy)
            if (safeState.activeMatchmaking) return Decision(false, "active-matchmaking", strategy)
            if (safeState.terminalCleanupPending) return Decision(false, "terminal-cleanup-pending", strategy)
            return Decision(true, "schedule-update-accepted", strategy)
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
        if (request.operation == BetaSelectorOperation.RESUME_MANUAL_TEST ||
            request.operation == BetaSelectorOperation.PAUSE_MANUAL_TEST
        ) {
            if (request.runMode !in BetaSelectorAllowlist.runModes) {
                return Decision(false, "run-mode-not-allowlisted")
            }
            if (request.strategyId !in BetaSelectorAllowlist.strategyIds) {
                return Decision(false, "strategy-not-allowlisted")
            }
            val strategy = strategies.firstOrNull { it.id == request.strategyId }
                ?: return Decision(false, "strategy-not-loaded")
            val requestedMode = RunModeEnum.valueOf(request.runMode)
            if (requestedMode !in strategy.runModes) {
                return Decision(false, "strategy-does-not-support-${request.runMode.lowercase()}", strategy)
            }
            if (!safeState.manualTestLeaseActive) {
                return Decision(false, "manual-test-lease-required", strategy)
            }
            val leaseExpiry = safeState.manualTestLeaseExpiresAtEpochMs
            if (leaseExpiry == null || leaseExpiry <= nowEpochMs) {
                return Decision(false, "manual-test-lease-expired", strategy)
            }
            if (safeState.manualTestLeaseRunMode != request.runMode ||
                safeState.manualTestLeaseStrategyId != request.strategyId
            ) {
                return Decision(false, "manual-test-selection-mismatch", strategy)
            }
            if (request.operation == BetaSelectorOperation.RESUME_MANUAL_TEST) {
                if (!safeState.manualTestStartAvailable) {
                    return Decision(false, "manual-test-start-already-consumed", strategy)
                }
                if (!safeState.paused) return Decision(false, "paused-required", strategy)
                if (safeState.working) return Decision(false, "working", strategy)
                if (safeState.gameAlive) return Decision(false, "game-alive", strategy)
                if (safeState.currentSessionReady) return Decision(false, "current-game-session", strategy)
                if (safeState.inWar) return Decision(false, "active-game", strategy)
                if (safeState.activeMatchmaking) return Decision(false, "active-matchmaking", strategy)
            }
            return Decision(true, if (request.operation == BetaSelectorOperation.PAUSE_MANUAL_TEST) {
                "manual-test-pause-accepted"
            } else {
                "manual-test-resume-accepted"
            }, strategy)
        }
        if (request.operation != BetaSelectorOperation.SELECT) {
            return Decision(false, "unsupported-operation")
        }
        if (safeState.manualTestLeaseActive) {
            return Decision(false, "manual-test-lease-active")
        }
        if (request.runMode !in BetaSelectorAllowlist.runModes) {
            return Decision(false, "run-mode-not-allowlisted")
        }
        if (request.strategyId !in BetaSelectorAllowlist.strategyIds) {
            return Decision(false, "strategy-not-allowlisted")
        }
        val strategy = strategies.firstOrNull { it.id == request.strategyId }
            ?: return Decision(false, "strategy-not-loaded")
        val requestedMode = RunModeEnum.valueOf(request.runMode)
        if (requestedMode !in strategy.runModes) {
            return Decision(false, "strategy-does-not-support-${request.runMode.lowercase()}")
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
    private val resumeManualTest: (BetaSelectorRequest) -> Unit = {},
    private val pauseManualTest: (BetaSelectorRequest) -> Unit = {},
    private val updateScheduleRuleMode: (BetaSelectorRequest) -> BetaSelectorScheduleRuleReadback = {
        error("schedule-rule-update-not-configured")
    },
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
            if (request.operation == BetaSelectorOperation.SET_ACTIVE_SCHEDULE_RULE_CASUAL) {
                val changed = updateScheduleRuleMode(request)
                val matchesRequest = changed.presetId == request.schedulePresetId &&
                    changed.ruleIndex == request.scheduleRuleIndex &&
                    changed.runMode == BetaSelectorAllowlist.CASUAL_MODE &&
                    changed.startTime == request.expectedScheduleStartTime &&
                    changed.endTime == request.expectedScheduleEndTime &&
                    changed.strategyId == request.strategyId
                val after = readback().copy(
                    schedulePresetId = changed.presetId,
                    scheduleRuleIndex = changed.ruleIndex,
                    scheduleRuleRunMode = changed.runMode,
                    scheduleRuleStartTime = changed.startTime,
                    scheduleRuleEndTime = changed.endTime,
                    scheduleRuleStrategyId = changed.strategyId,
                )
                if (!matchesRequest || after.identity != identity ||
                    after.schedulePresetId != request.schedulePresetId ||
                    after.scheduleRuleIndex != request.scheduleRuleIndex ||
                    after.scheduleRuleRunMode != BetaSelectorAllowlist.CASUAL_MODE ||
                    after.scheduleRuleStartTime != request.expectedScheduleStartTime ||
                    after.scheduleRuleEndTime != request.expectedScheduleEndTime ||
                    after.scheduleRuleStrategyId != request.strategyId
                ) {
                    response(request.requestId, false, "schedule-update-readback-mismatch", after.identity)
                } else {
                    BetaSelectorResponse(request.requestId, true, "schedule-rule-updated", after)
                }
            } else if (request.operation == BetaSelectorOperation.CANCEL_MANUAL_TEST_LEASE) {
                cancelManualTestLease()
                val after = readback()
                if (after.manualTestLeaseState != BetaSelectorManualLeaseState.NONE) {
                    response(request.requestId, false, "manual-lease-cancel-readback-mismatch", after.identity)
                } else {
                    BetaSelectorResponse(request.requestId, true, "manual-test-lease-cancelled", after)
                }
            } else if (request.operation == BetaSelectorOperation.RESUME_MANUAL_TEST) {
                resumeManualTest(request)
                val after = readback()
                if (after.identity != identity ||
                    after.manualTestLeaseState != BetaSelectorManualLeaseState.ACTIVE ||
                    after.runMode != request.runMode ||
                    after.strategyId != request.strategyId
                ) {
                    response(request.requestId, false, "manual-test-resume-readback-mismatch", after.identity)
                } else {
                    BetaSelectorResponse(request.requestId, true, "manual-test-resume-requested", after)
                }
            } else if (request.operation == BetaSelectorOperation.PAUSE_MANUAL_TEST) {
                pauseManualTest(request)
                val after = readback()
                if (after.identity != identity ||
                    after.manualTestLeaseState != BetaSelectorManualLeaseState.ACTIVE ||
                    after.runMode != request.runMode ||
                    after.strategyId != request.strategyId
                ) {
                    response(request.requestId, false, "manual-test-pause-readback-mismatch", after.identity)
                } else {
                    BetaSelectorResponse(request.requestId, true, "manual-test-pause-requested", after)
                }
            } else {
                val strategy = decision.strategy
                    ?: return response(request.requestId, false, "strategy-not-loaded", identity)
                if (request.manualTestLeaseExpiresAtEpochMs != null) {
                    beginManualTestLease(request)
                    manualLeaseStarted = true
                }
                val requestedMode = RunModeEnum.valueOf(request.runMode)
                applySelection(requestedMode, strategy)
                val after = readback()
                val leaseMatches = request.manualTestLeaseExpiresAtEpochMs == null ||
                    after.manualTestLeaseState == BetaSelectorManualLeaseState.ACTIVE &&
                    after.manualTestLeaseExpiresAtEpochMs == request.manualTestLeaseExpiresAtEpochMs
                if (!leaseMatches || after.identity != identity ||
                    after.runMode != requestedMode.name ||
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
