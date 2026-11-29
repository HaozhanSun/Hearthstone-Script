package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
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
        BetaSelectorStrategyDescriptor(BetaSelectorAllowlist.ELEMENTAL_MAGE_MCTS_ID, "Elemental Mage MCTS", setOf(RunModeEnum.CASUAL)),
        BetaSelectorStrategyDescriptor(BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID, "海盗战", setOf(RunModeEnum.CASUAL)),
        BetaSelectorStrategyDescriptor(BetaSelectorAllowlist.PIRATE_DEMON_HUNTER_MCTS_ID, "海盗瞎", setOf(RunModeEnum.CASUAL)),
    )

    private fun request(id: String, strategyId: String) = BetaSelectorRequest(
        id,
        identity,
        BetaSelectorAllowlist.CASUAL_MODE,
        strategyId,
        Long.MAX_VALUE,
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
        val malformed = BetaSelectorCommandCodec.encodeRequest(request) + "arbitraryConfigKey=value\n"
        var rejected = false
        try {
            BetaSelectorCommandCodec.parseRequest(malformed)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }
}
