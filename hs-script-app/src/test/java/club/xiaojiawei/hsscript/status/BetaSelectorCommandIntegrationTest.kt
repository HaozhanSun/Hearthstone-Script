package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import club.xiaojiawei.hsscript.bean.WorkTime
import club.xiaojiawei.hsscript.bean.WorkTimeRule
import club.xiaojiawei.hsscript.bean.WorkTimeRuleSet
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class BetaSelectorCommandIntegrationTest {

    private val identity = BetaSelectorRuntimeIdentity(
        "beta", "4.16.838-local", "2026-11-28 03:00:00 PST", "hs-script-app", "beta.jar|abcdef0123456789",
    )
    private val catalog = listOf(
        BetaSelectorStrategyDescriptor(BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID, "Elemental Mage MCTS", setOf(RunModeEnum.CASUAL, RunModeEnum.WILD)),
        BetaSelectorStrategyDescriptor(BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID, "海盗战", setOf(RunModeEnum.CASUAL, RunModeEnum.WILD)),
        BetaSelectorStrategyDescriptor(BetaSelectorAllowlist.PIRATE_DEMON_HUNTER_MCTS_ID, "海盗瞎", setOf(RunModeEnum.CASUAL, RunModeEnum.WILD)),
    )

    private fun request(
        id: String,
        strategyId: String,
        runMode: String = BetaSelectorAllowlist.CASUAL_MODE,
        operation: String = BetaSelectorOperation.SELECT,
        manualTestLeaseExpiresAtEpochMs: Long? = null,
    ) = BetaSelectorRequest(
        id,
        identity,
        runMode,
        strategyId,
        Long.MAX_VALUE,
        operation,
        manualTestLeaseExpiresAtEpochMs,
    )

    private fun state() = BetaSelectorSafeState(
        paused = true,
        working = false,
        gameAlive = false,
        currentSessionReady = false,
        inWar = false,
        activeMatchmaking = false,
        scheduleOverrideActive = false,
    )

    @Test
    fun `accepted request applies once and acknowledges exact readback for each catalog strategy`() {
        catalog.forEach { target ->
            var selectedMode: RunModeEnum? = null
            var selectedStrategy: String? = null
            val applies = AtomicInteger()
            val service = BetaSelectorCommandService(
                expectedIdentity = { identity },
                safeState = ::state,
                strategies = { catalog },
                applySelection = { mode, strategy ->
                    applies.incrementAndGet()
                    selectedMode = mode
                    selectedStrategy = strategy.id
                },
                readback = {
                    BetaSelectorReadback(
                        identity,
                        selectedMode?.name,
                        selectedStrategy,
                        target.name,
                        RuntimeSelectionState.USER_DEFAULT.name,
                    )
                },
            )
            val response = service.handle(request("request-${target.id}", target.id))
            assertTrue(response.accepted, target.id)
            assertEquals(1, applies.get())
            assertEquals(target.id, response.readback.strategyId)
            assertEquals("CASUAL", response.readback.runMode)
        }
    }

    @Test
    fun `Wild selector lease binds exact mode and strategy without starting gameplay`() {
        val target = catalog.first()
        var selectedMode: RunModeEnum? = null
        var selectedStrategy: String? = null
        var leaseRequest: BetaSelectorRequest? = null
        var applications = 0
        var resumes = 0
        val leaseExpiry = System.currentTimeMillis() + 5L * 60L * 1000L
        val service = BetaSelectorCommandService(
            expectedIdentity = { identity },
            safeState = ::state,
            strategies = { catalog },
            beginManualTestLease = { leaseRequest = it },
            resumeManualTest = { resumes++ },
            applySelection = { mode, strategy ->
                applications++
                selectedMode = mode
                selectedStrategy = strategy.id
            },
            readback = {
                BetaSelectorReadback(
                    identity, selectedMode?.name, selectedStrategy, target.name,
                    RuntimeSelectionState.USER_DEFAULT.name,
                    if (leaseRequest != null) BetaSelectorManualLeaseState.ACTIVE else BetaSelectorManualLeaseState.NONE,
                    leaseRequest?.manualTestLeaseExpiresAtEpochMs,
                )
            },
        )
        val response = service.handle(request(
            "wild-selection",
            target.id,
            runMode = BetaSelectorAllowlist.WILD_MODE,
            manualTestLeaseExpiresAtEpochMs = leaseExpiry,
        ))

        assertTrue(response.accepted)
        assertEquals(identity, response.readback.identity)
        assertEquals(RunModeEnum.WILD.name, response.readback.runMode)
        assertEquals(target.id, response.readback.strategyId)
        assertEquals(RunModeEnum.WILD.name, leaseRequest?.runMode)
        assertEquals(target.id, leaseRequest?.strategyId)
        assertEquals(1, applications)
        assertEquals(0, resumes, "SELECT must never start gameplay")
    }

    @Test
    fun `unsafe state rejects before applier and preserves selector`() {
        val applies = AtomicInteger()
        val service = BetaSelectorCommandService(
            expectedIdentity = { identity },
            safeState = { state().copy(activeMatchmaking = true) },
            strategies = { catalog },
            applySelection = { _, _ -> applies.incrementAndGet() },
            readback = { BetaSelectorReadback(identity, null, null, null, RuntimeSelectionState.USER_DEFAULT.name) },
        )
        val response = service.handle(request("queue-request", BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID))
        assertFalse(response.accepted)
        assertEquals("active-matchmaking", response.reason)
        assertEquals(0, applies.get())
    }

    @Test
    fun `expired FX lease cannot mutate selector after a slow probe`() {
        val applies = AtomicInteger()
        val service = BetaSelectorCommandService(
            expectedIdentity = { identity },
            safeState = ::state,
            strategies = { catalog },
            applySelection = { _, _ -> applies.incrementAndGet() },
            readback = { BetaSelectorReadback(identity, null, null, null, RuntimeSelectionState.USER_DEFAULT.name) },
        )
        val response = service.handle(
            request("expired-request", BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID),
            beginCommit = { false },
        )
        assertFalse(response.accepted)
        assertEquals("ui-apply-timeout", response.reason)
        assertEquals(0, applies.get())
    }

    @Test
    fun `watcher lease cancels queued or applying work but cannot cancel completed work`() {
        val queued = BetaSelectorCommandLease()
        assertTrue(queued.cancel())
        assertFalse(queued.claim())
        assertFalse(queued.beginCommit())

        val applying = BetaSelectorCommandLease()
        assertTrue(applying.claim())
        assertTrue(applying.beginCommit())
        assertFalse(applying.cancel())
        assertTrue(applying.complete())
        assertFalse(applying.beginCommit())

        val cancelledApplying = BetaSelectorCommandLease()
        assertTrue(cancelledApplying.claim())
        assertTrue(cancelledApplying.cancel())
        assertFalse(cancelledApplying.beginCommit())

        val completed = BetaSelectorCommandLease()
        assertTrue(completed.claim())
        assertTrue(completed.beginCommit())
        assertTrue(completed.complete())
        assertFalse(completed.cancel())
        assertFalse(completed.beginCommit())
    }

    @Test
    fun `wire codec round trips identity and rejects arbitrary fields`() {
        val request = request("codec-request", BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID)
        assertEquals(request, BetaSelectorCommandCodec.parseRequest(BetaSelectorCommandCodec.encodeRequest(request)))
        val manualRequest = request(
            "manual-codec-request",
            BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID,
            manualTestLeaseExpiresAtEpochMs = 1_700_000_000_000L,
        )
        assertEquals(manualRequest, BetaSelectorCommandCodec.parseRequest(BetaSelectorCommandCodec.encodeRequest(manualRequest)))
        val cancelRequest = request(
            "cancel-codec-request",
            "",
            runMode = "",
            operation = BetaSelectorOperation.CANCEL_MANUAL_TEST_LEASE,
        )
        assertEquals(cancelRequest, BetaSelectorCommandCodec.parseRequest(BetaSelectorCommandCodec.encodeRequest(cancelRequest)))
        val resumeRequest = request(
            "resume-codec-request",
            BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID,
            operation = BetaSelectorOperation.RESUME_MANUAL_TEST,
        )
        assertEquals(resumeRequest, BetaSelectorCommandCodec.parseRequest(BetaSelectorCommandCodec.encodeRequest(resumeRequest)))
        val pauseRequest = request(
            "pause-codec-request",
            BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID,
            operation = BetaSelectorOperation.PAUSE_MANUAL_TEST,
        )
        assertEquals(pauseRequest, BetaSelectorCommandCodec.parseRequest(BetaSelectorCommandCodec.encodeRequest(pauseRequest)))
        val scheduleRequest = request(
            "schedule-codec-request",
            BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
            operation = BetaSelectorOperation.SET_ACTIVE_SCHEDULE_RULE_CASUAL,
        ).copy(
            schedulePresetId = "preset-three",
            scheduleRuleIndex = 1,
            expectedScheduleStartTime = "00:00",
            expectedScheduleEndTime = "00:00",
            expectedScheduleRunMode = "WILD",
        )
        assertEquals(scheduleRequest, BetaSelectorCommandCodec.parseRequest(
            BetaSelectorCommandCodec.encodeRequest(scheduleRequest),
        ))
        val malformed = BetaSelectorCommandCodec.encodeRequest(request) + "arbitraryConfigKey=value\n"
        var rejected = false
        try {
            BetaSelectorCommandCodec.parseRequest(malformed)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun `explicit manual lease bypasses active schedule and cancel restores it`() {
        var manualLeaseActive = false
        var appliedStrategy: String? = null
        var restored = 0
        val leaseExpiry = System.currentTimeMillis() + 5L * 60L * 1000L
        val service = BetaSelectorCommandService(
            expectedIdentity = { identity },
            safeState = {
                state().copy(
                    scheduleOverrideActive = true,
                    manualTestLeaseActive = manualLeaseActive,
                )
            },
            strategies = { catalog },
            beginManualTestLease = { manualLeaseActive = true },
            cancelManualTestLease = {
                manualLeaseActive = false
                restored++
            },
            applySelection = { _, strategy -> appliedStrategy = strategy.id },
            readback = {
                BetaSelectorReadback(
                    identity,
                    if (manualLeaseActive) RunModeEnum.CASUAL.name else RunModeEnum.WILD.name,
                    appliedStrategy,
                    catalog.firstOrNull { it.id == appliedStrategy }?.name,
                    if (manualLeaseActive) RuntimeSelectionState.USER_DEFAULT.name else RuntimeSelectionState.SCHEDULE_CONFIRMED.name,
                    if (manualLeaseActive) BetaSelectorManualLeaseState.ACTIVE else BetaSelectorManualLeaseState.NONE,
                    if (manualLeaseActive) leaseExpiry else null,
                )
            },
        )

        val selected = service.handle(
            request(
                "manual-selection",
                BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID,
                manualTestLeaseExpiresAtEpochMs = leaseExpiry,
            ),
        )
        assertTrue(selected.accepted)
        assertEquals(BetaSelectorManualLeaseState.ACTIVE, selected.readback.manualTestLeaseState)
        assertEquals(BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID, selected.readback.strategyId)

        val cancelled = service.handle(
            request("manual-cancel", "", runMode = "", operation = BetaSelectorOperation.CANCEL_MANUAL_TEST_LEASE),
        )
        assertTrue(cancelled.accepted)
        assertEquals("manual-test-lease-cancelled", cancelled.reason)
        assertEquals(BetaSelectorManualLeaseState.NONE, cancelled.readback.manualTestLeaseState)
        assertEquals(RuntimeSelectionState.SCHEDULE_CONFIRMED.name, cancelled.readback.state)
        assertEquals(1, restored)
    }

    @Test
    fun `resume request dispatches the production start callback once for a matching active lease`() {
        val leaseExpiry = System.currentTimeMillis() + 5L * 60L * 1000L
        var startAvailable = true
        var starts = 0
        val service = BetaSelectorCommandService(
            expectedIdentity = { identity },
            safeState = {
                state().copy(
                    manualTestLeaseActive = true,
                    manualTestLeaseExpiresAtEpochMs = leaseExpiry,
                    manualTestLeaseRunMode = RunModeEnum.CASUAL.name,
                    manualTestLeaseStrategyId = BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID,
                    manualTestStartAvailable = startAvailable,
                )
            },
            strategies = { catalog },
            applySelection = { _, _ -> error("resume must not reselect") },
            resumeManualTest = {
                starts++
                startAvailable = false
            },
            readback = {
                BetaSelectorReadback(
                    identity,
                    RunModeEnum.CASUAL.name,
                    BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID,
                    "Elemental Mage MCTS",
                    RuntimeSelectionState.USER_DEFAULT.name,
                    BetaSelectorManualLeaseState.ACTIVE,
                    leaseExpiry,
                )
            },
        )

        val first = service.handle(request(
            "resume-once",
            BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID,
            operation = BetaSelectorOperation.RESUME_MANUAL_TEST,
        ))
        assertTrue(first.accepted)
        assertEquals("manual-test-resume-requested", first.reason)
        assertEquals(1, starts)

        val duplicate = service.handle(request(
            "resume-duplicate",
            BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID,
            operation = BetaSelectorOperation.RESUME_MANUAL_TEST,
        ))
        assertFalse(duplicate.accepted)
        assertEquals("manual-test-start-already-consumed", duplicate.reason)
        assertEquals(1, starts)
    }

    @Test
    fun `pause request is idempotent and uses the separate production pause callback`() {
        val leaseExpiry = System.currentTimeMillis() + 5L * 60L * 1000L
        var pauses = 0
        val service = BetaSelectorCommandService(
            expectedIdentity = { identity },
            safeState = {
                state().copy(
                    paused = false,
                    working = true,
                    gameAlive = true,
                    currentSessionReady = true,
                    inWar = true,
                    manualTestLeaseActive = true,
                    manualTestLeaseExpiresAtEpochMs = leaseExpiry,
                    manualTestLeaseRunMode = RunModeEnum.CASUAL.name,
                    manualTestLeaseStrategyId = BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
                )
            },
            strategies = { catalog },
            applySelection = { _, _ -> error("pause must not reselect") },
            pauseManualTest = { pauses++ },
            readback = {
                BetaSelectorReadback(
                    identity,
                    RunModeEnum.CASUAL.name,
                    BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
                    "海盗战",
                    RuntimeSelectionState.USER_DEFAULT.name,
                    BetaSelectorManualLeaseState.ACTIVE,
                    leaseExpiry,
                    paused = pauses > 0,
                )
            },
        )
        val request = request(
            "pause-once-or-more",
            BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
            operation = BetaSelectorOperation.PAUSE_MANUAL_TEST,
        )
        assertTrue(service.handle(request).accepted)
        assertTrue(service.handle(request.copy(requestId = "pause-again")).accepted)
        assertEquals(2, pauses)
    }

    @Test
    fun `lease expiry coordinator posts one FX restoration and allows a later retry`() {
        val queued = ArrayDeque<() -> Unit>()
        val coordinator = BetaSelectorManualTestLeaseExpiryCoordinator { action -> queued.addLast(action) }
        var restored = false

        assertTrue(coordinator.post { restored = true })
        assertFalse(coordinator.post { error("duplicate FX restoration") })
        assertFalse(restored)

        queued.removeFirst().invoke()
        assertTrue(restored)
        assertTrue(coordinator.post { })
    }

    @Test
    fun `schedule update consumer mutates one verified row and acknowledges persisted mode`() {
        val rules = mutableListOf(
            WorkTimeRule(WorkTime("00:00", "00:00"), emptySet(), RunModeEnum.WILD, "other", setOf(1), true),
            WorkTimeRule(WorkTime("00:00", "00:00"), emptySet(), RunModeEnum.WILD,
                BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID, setOf(2), true),
        )
        var persistedPreset = WorkTimeRuleSet("预设3", rules, id = "preset-three")
        val operation = BetaScheduleRuleModeUpdateTestIdentity.request(identity)
        val service = BetaSelectorCommandService(
            expectedIdentity = { identity },
            safeState = ::state,
            strategies = { catalog },
            applySelection = { _, _ -> error("schedule update must not change the user selector") },
            readback = {
                BetaSelectorReadback(identity, RunModeEnum.WILD.name, null, null,
                    RuntimeSelectionState.SCHEDULE_CONFIRMED.name)
            },
            updateScheduleRuleMode = { request ->
                val result = BetaScheduleRuleModeUpdate.apply(listOf(persistedPreset), "preset-three", request)
                persistedPreset = result.ruleSets.single()
                result.readback
            },
        )

        val response = service.handle(operation)

        assertTrue(response.accepted, response.reason)
        assertEquals("schedule-rule-updated", response.reason)
        assertEquals("preset-three", response.readback.schedulePresetId)
        assertEquals(1, response.readback.scheduleRuleIndex)
        assertEquals("CASUAL", response.readback.scheduleRuleRunMode)
        assertEquals(listOf(RunModeEnum.WILD, RunModeEnum.CASUAL), persistedPreset.getTimeRules().map { it.runMode })
    }
}

private object BetaScheduleRuleModeUpdateTestIdentity {
    fun request(identity: BetaSelectorRuntimeIdentity) = BetaSelectorRequest(
        requestId = "schedule-consumer",
        identity = identity,
        runMode = "CASUAL",
        strategyId = BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID,
        operation = BetaSelectorOperation.SET_ACTIVE_SCHEDULE_RULE_CASUAL,
        schedulePresetId = "preset-three",
        scheduleRuleIndex = 1,
        expectedScheduleStartTime = "00:00",
        expectedScheduleEndTime = "00:00",
        expectedScheduleRunMode = "WILD",
    )
}
