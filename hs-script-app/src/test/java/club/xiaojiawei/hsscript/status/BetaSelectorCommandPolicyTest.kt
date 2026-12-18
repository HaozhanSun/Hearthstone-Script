package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BetaSelectorCommandPolicyTest {
    private val identity = BetaSelectorRuntimeIdentity(
        channel = "beta",
        version = "4.16.838-local",
        buildTimestampPacific = "2026-11-28 03:00:00 PST",
        artifactId = "hs-script-app",
        deploymentId = "hs-script_v4.16.838-local.jar|1234567890abcdef",
    )
    private val strategies = listOf(
        BetaSelectorStrategyDescriptor(
            BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID,
            "Elemental Mage MCTS",
            setOf(RunModeEnum.WILD, RunModeEnum.CASUAL),
        ),
        BetaSelectorStrategyDescriptor(
            BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
            "海盗战",
            setOf(RunModeEnum.WILD, RunModeEnum.CASUAL),
        ),
        BetaSelectorStrategyDescriptor(
            BetaSelectorAllowlist.PIRATE_DEMON_HUNTER_MCTS_ID,
            "海盗瞎",
            setOf(RunModeEnum.WILD, RunModeEnum.CASUAL),
        ),
    )

    private fun request(
        strategyId: String = BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
        requestIdentity: BetaSelectorRuntimeIdentity = identity,
        runMode: String = BetaSelectorAllowlist.CASUAL_MODE,
        expiresAtEpochMs: Long = Long.MAX_VALUE,
        operation: String = BetaSelectorOperation.SELECT,
        manualTestLeaseExpiresAtEpochMs: Long? = null,
    ) = BetaSelectorRequest(
        "request-1", requestIdentity, runMode, strategyId, expiresAtEpochMs,
        operation, manualTestLeaseExpiresAtEpochMs,
    )

    private fun safeState(
        paused: Boolean = true,
        working: Boolean = false,
        gameAlive: Boolean = false,
        currentSessionReady: Boolean = false,
        inWar: Boolean = false,
        activeMatchmaking: Boolean = false,
        scheduleOverrideActive: Boolean = false,
        manualTestLeaseActive: Boolean = false,
        manualTestLeaseExpiresAtEpochMs: Long? = null,
        manualTestLeaseRunMode: String? = null,
        manualTestLeaseStrategyId: String? = null,
        manualTestStartAvailable: Boolean = false,
        terminalCleanupPending: Boolean = false,
    ) = BetaSelectorSafeState(
        paused, working, gameAlive, currentSessionReady, inWar,
        activeMatchmaking, scheduleOverrideActive, manualTestLeaseActive,
        manualTestLeaseExpiresAtEpochMs, manualTestLeaseRunMode, manualTestLeaseStrategyId,
        manualTestStartAvailable, terminalCleanupPending,
    )

    @Test
    fun `allowlisted strategies accept Casual and Wild only in exact idle beta state`() {
        strategies.forEach { strategy ->
            for (mode in BetaSelectorAllowlist.runModes) {
                val decision = BetaSelectorCommandPolicy.evaluate(
                    request(strategyId = strategy.id, runMode = mode), identity, safeState(), strategies,
                )
                assertTrue(decision.accepted, "${strategy.id} $mode")
                assertEquals(strategy.id, decision.strategy?.id)
            }
        }
    }

    @Test
    fun `channel identity and selectors are closed allowlists`() {
        assertEquals("channel-identity-mismatch", BetaSelectorCommandPolicy.evaluate(
            request(requestIdentity = identity.copy(channel = "release-candidate")),
            identity,
            safeState(),
            strategies,
        ).reason)
        assertEquals("runtime-identity-mismatch", BetaSelectorCommandPolicy.evaluate(
            request(requestIdentity = identity.copy(deploymentId = "old")),
            identity,
            safeState(),
            strategies,
        ).reason)
        assertEquals("run-mode-not-allowlisted", BetaSelectorCommandPolicy.evaluate(
            request(runMode = "STANDARD"), identity, safeState(), strategies,
        ).reason)
        assertEquals("strategy-not-allowlisted", BetaSelectorCommandPolicy.evaluate(
            request(strategyId = "arbitrary-id"), identity, safeState(), strategies,
        ).reason)
    }

    @Test
    fun `every safety fence rejects without changing selector`() {
        val cases = listOf(
            safeState(paused = false) to "paused-required",
            safeState(working = true) to "working",
            safeState(gameAlive = true) to "game-alive",
            safeState(currentSessionReady = true) to "current-game-session",
            safeState(inWar = true) to "active-game",
            safeState(activeMatchmaking = true) to "active-matchmaking",
            safeState(scheduleOverrideActive = true) to "schedule-override-active",
        )
        cases.forEach { (state, reason) ->
            val decision = BetaSelectorCommandPolicy.evaluate(request(), identity, state, strategies)
            assertFalse(decision.accepted, reason)
            assertEquals(reason, decision.reason)
        }
    }

    @Test
    fun `strategy must be loaded and explicitly support casual`() {
        assertEquals("strategy-not-loaded", BetaSelectorCommandPolicy.evaluate(
            request(strategyId = BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID),
            identity, safeState(), strategies.drop(1),
        ).reason)
        val wildOnly = strategies.map { it.copy(runModes = setOf(RunModeEnum.WILD)) }
        assertEquals("strategy-does-not-support-casual", BetaSelectorCommandPolicy.evaluate(
            request(), identity, safeState(), wildOnly,
        ).reason)
        val casualOnly = strategies.map { it.copy(runModes = setOf(RunModeEnum.CASUAL)) }
        assertEquals("strategy-does-not-support-wild", BetaSelectorCommandPolicy.evaluate(
            request(runMode = BetaSelectorAllowlist.WILD_MODE), identity, safeState(), casualOnly,
        ).reason)
    }

    @Test
    fun `expired request is rejected before any selector safety decision`() {
        val decision = BetaSelectorCommandPolicy.evaluate(
            request(expiresAtEpochMs = 1_000L),
            identity,
            safeState(),
            strategies,
            nowEpochMs = 1_000L,
        )
        assertFalse(decision.accepted)
        assertEquals("request-expired", decision.reason)
    }

    @Test
    fun `missing embedded or deployment identity is fail closed`() {
        val decision = BetaSelectorCommandPolicy.evaluate(
            request(requestIdentity = identity.copy(deploymentId = "")),
            identity.copy(deploymentId = ""),
            safeState(),
            strategies,
        )
        assertFalse(decision.accepted)
        assertEquals("runtime-identity-unavailable", decision.reason)
    }

    @Test
    fun `explicit manual test lease is the only schedule bypass and is bounded`() {
        val now = 1_000_000L
        val decision = BetaSelectorCommandPolicy.evaluate(
            request(manualTestLeaseExpiresAtEpochMs = now + 5L * 60L * 1000L),
            identity,
            safeState(scheduleOverrideActive = true),
            strategies,
            nowEpochMs = now,
        )
        assertTrue(decision.accepted)

        assertEquals("manual-test-lease-duration-invalid", BetaSelectorCommandPolicy.evaluate(
            request(manualTestLeaseExpiresAtEpochMs = now + 59_999L),
            identity,
            safeState(scheduleOverrideActive = true),
            strategies,
            nowEpochMs = now,
        ).reason)
        assertEquals("manual-test-lease-duration-invalid", BetaSelectorCommandPolicy.evaluate(
            request(manualTestLeaseExpiresAtEpochMs = now - 1L),
            identity,
            safeState(scheduleOverrideActive = true),
            strategies,
            nowEpochMs = now,
        ).reason)
        assertEquals("manual-test-lease-duration-invalid", BetaSelectorCommandPolicy.evaluate(
            request(manualTestLeaseExpiresAtEpochMs = now + BetaSelectorCommandPolicy.MANUAL_TEST_MAX_DURATION_MS + 1L),
            identity,
            safeState(scheduleOverrideActive = true),
            strategies,
            nowEpochMs = now,
        ).reason)
    }

    @Test
    fun `active manual lease rejects replacement but allows safe explicit cancel`() {
        assertEquals("manual-test-lease-active", BetaSelectorCommandPolicy.evaluate(
            request(), identity, safeState(manualTestLeaseActive = true), strategies,
        ).reason)

        val cancel = BetaSelectorCommandPolicy.evaluate(
            request(
                strategyId = "",
                runMode = "",
                operation = BetaSelectorOperation.CANCEL_MANUAL_TEST_LEASE,
            ),
            identity,
            safeState(manualTestLeaseActive = true),
            strategies,
        )
        assertTrue(cancel.accepted)
        assertEquals("cancel-accepted", cancel.reason)

        val alreadyRestored = BetaSelectorCommandPolicy.evaluate(
            request(
                strategyId = "",
                runMode = "",
                operation = BetaSelectorOperation.CANCEL_MANUAL_TEST_LEASE,
            ),
            identity,
            safeState(manualTestLeaseActive = false),
            strategies,
        )
        assertTrue(alreadyRestored.accepted)
        assertEquals("cancel-already-restored", alreadyRestored.reason)
    }

    @Test
    fun `resume requires one matching unexpired manual lease and is one shot`() {
        val now = 2_000_000L
        val leaseState = safeState(
            manualTestLeaseActive = true,
            manualTestLeaseExpiresAtEpochMs = now + 5L * 60L * 1000L,
            manualTestLeaseRunMode = BetaSelectorAllowlist.CASUAL_MODE,
            manualTestLeaseStrategyId = BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
            manualTestStartAvailable = true,
        )
        val request = request(operation = BetaSelectorOperation.RESUME_MANUAL_TEST)
        val accepted = BetaSelectorCommandPolicy.evaluate(request, identity, leaseState, strategies, now)
        assertTrue(accepted.accepted)

        assertEquals("manual-test-lease-required", BetaSelectorCommandPolicy.evaluate(
            request,
            identity,
            leaseState.copy(manualTestLeaseActive = false),
            strategies,
            now,
        ).reason)
        assertEquals("manual-test-lease-expired", BetaSelectorCommandPolicy.evaluate(
            request,
            identity,
            leaseState.copy(manualTestLeaseExpiresAtEpochMs = now),
            strategies,
            now,
        ).reason)
        assertEquals("manual-test-selection-mismatch", BetaSelectorCommandPolicy.evaluate(
            request,
            identity,
            leaseState.copy(manualTestLeaseStrategyId = BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID),
            strategies,
            now,
        ).reason)
        assertEquals("manual-test-start-already-consumed", BetaSelectorCommandPolicy.evaluate(
            request,
            identity,
            leaseState.copy(manualTestStartAvailable = false),
            strategies,
            now,
        ).reason)
        listOf(
            leaseState.copy(paused = false) to "paused-required",
            leaseState.copy(working = true) to "working",
            leaseState.copy(gameAlive = true) to "game-alive",
            leaseState.copy(currentSessionReady = true) to "current-game-session",
            leaseState.copy(inWar = true) to "active-game",
            leaseState.copy(activeMatchmaking = true) to "active-matchmaking",
        ).forEach { (unsafe, reason) ->
            assertEquals(reason, BetaSelectorCommandPolicy.evaluate(
                request,
                identity,
                unsafe,
                strategies,
                now,
            ).reason)
        }

        val wildRequest = request(
            runMode = BetaSelectorAllowlist.WILD_MODE,
            operation = BetaSelectorOperation.RESUME_MANUAL_TEST,
        )
        assertTrue(BetaSelectorCommandPolicy.evaluate(
            wildRequest,
            identity,
            leaseState.copy(manualTestLeaseRunMode = BetaSelectorAllowlist.WILD_MODE),
            strategies,
            now,
        ).accepted)
        assertEquals("manual-test-selection-mismatch", BetaSelectorCommandPolicy.evaluate(
            wildRequest,
            identity,
            leaseState,
            strategies,
            now,
        ).reason)
    }

    @Test
    fun `pause action uses normal user pause boundary even with active game`() {
        val now = 2_000_000L
        val decision = BetaSelectorCommandPolicy.evaluate(
            request(operation = BetaSelectorOperation.PAUSE_MANUAL_TEST),
            identity,
            safeState(
                paused = false,
                working = true,
                gameAlive = true,
                currentSessionReady = true,
                inWar = true,
                manualTestLeaseActive = true,
                manualTestLeaseExpiresAtEpochMs = now + 5L * 60L * 1000L,
                manualTestLeaseRunMode = BetaSelectorAllowlist.CASUAL_MODE,
                manualTestLeaseStrategyId = BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
            ),
            strategies,
            now,
        )
        assertTrue(decision.accepted)
        assertEquals("manual-test-pause-accepted", decision.reason)
    }

    @Test
    fun `active schedule mode change requires exact casual target and all runtime safety fences`() {
        val update = request().copy(
            operation = BetaSelectorOperation.SET_ACTIVE_SCHEDULE_RULE_CASUAL,
            schedulePresetId = "preset-three",
            scheduleRuleIndex = 1,
            expectedScheduleStartTime = "00:00",
            expectedScheduleEndTime = "00:00",
            expectedScheduleRunMode = "WILD",
        )
        assertTrue(BetaSelectorCommandPolicy.evaluate(
            update, identity, safeState(scheduleOverrideActive = true), strategies,
        ).accepted, "a normal active schedule is the target of this operation")
        assertEquals("terminal-cleanup-pending", BetaSelectorCommandPolicy.evaluate(
            update, identity, safeState(terminalCleanupPending = true), strategies,
        ).reason)
        listOf(
            safeState(paused = false) to "paused-required",
            safeState(working = true) to "working",
            safeState(manualTestLeaseActive = true) to "manual-test-lease-active",
            safeState(gameAlive = true) to "game-alive",
            safeState(currentSessionReady = true) to "current-game-session",
            safeState(inWar = true) to "active-game",
            safeState(activeMatchmaking = true) to "active-matchmaking",
        ).forEach { (unsafe, reason) ->
            assertEquals(reason, BetaSelectorCommandPolicy.evaluate(update, identity, unsafe, strategies).reason)
        }
        assertEquals("schedule-update-identity-invalid", BetaSelectorCommandPolicy.evaluate(
            update.copy(expectedScheduleStartTime = "25:00"), identity, safeState(), strategies,
        ).reason)
        assertEquals("schedule-update-identity-invalid", BetaSelectorCommandPolicy.evaluate(
            update.copy(expectedScheduleRunMode = "CASUAL"), identity, safeState(), strategies,
        ).reason)
    }
}
