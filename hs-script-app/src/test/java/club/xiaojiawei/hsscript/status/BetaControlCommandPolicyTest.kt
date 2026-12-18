package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BetaControlCommandPolicyTest {
    private val identity = BetaControlRuntimeIdentity("beta", "v", "t", "a", "d", "h")
    private val strategy = BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID
    private fun state(
        token: String = "state",
        paused: Boolean = true,
        working: Boolean = false,
        gameAlive: Boolean = false,
        session: Boolean = false,
        war: Boolean = false,
        matchmaking: Boolean = false,
        terminal: Boolean = false,
    ) = BetaControlSafeState(token, paused, working, gameAlive, session, war, matchmaking, terminal, false, "CASUAL", strategy, "Pirate", 2, false, "DISABLED", false, "")

    private fun request(
        operation: String,
        token: String = "state",
        mode: String = "",
        strategyId: String = "",
        enabled: Boolean? = null,
        minutes: Int? = null,
        deckSlot: Int? = null,
    ) = BetaControlRequest("req-1", identity, 44, 10_000, operation, token, mode, strategyId, deckSlot, enabled, minutes, "", null, "", "", "")

    @Test
    fun `identity is bound to pid hash deployment and short expiry`() {
        val valid = request(BetaControlOperation.GET_STATE)
        assertNull(BetaControlCommandPolicy.validateIdentity(valid, identity, 44, 1))
        assertEquals("process-id-mismatch", BetaControlCommandPolicy.validateIdentity(valid.copy(processId = 45), identity, 44, 1))
        assertEquals("runtime-identity-mismatch", BetaControlCommandPolicy.validateIdentity(valid.copy(identity = identity.copy(appJarSha256 = "old")), identity, 44, 1))
        assertEquals("request-expired", BetaControlCommandPolicy.validateIdentity(valid.copy(expiresAtEpochMs = 1), identity, 44, 2))
        assertEquals("request-expiry-too-long", BetaControlCommandPolicy.validateIdentity(valid.copy(expiresAtEpochMs = 40_000), identity, 44, 1))
    }

    @Test
    fun `start is accepted only through the existing idle paused controller gate`() {
        val strategies = setOf(strategy)
        val modes = mapOf(strategy to setOf(RunModeEnum.CASUAL))
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.START), state(), strategies, modes))
        assertEquals("state-token-mismatch", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.START, token = "stale"), state(), strategies, modes))
        assertEquals("paused-required", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.START), state(paused = false), strategies, modes))
        assertEquals("working", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.START), state(working = true), strategies, modes))
        assertEquals("game-alive", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.START), state(gameAlive = true), strategies, modes))
        assertEquals("current-game-session", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.START), state(session = true), strategies, modes))
        assertEquals("active-matchmaking", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.START), state(matchmaking = true), strategies, modes))
        assertEquals("terminal-cleanup-pending", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.START), state(terminal = true), strategies, modes))
    }

    @Test
    fun `selection and debug controls remain allowlisted and bounded`() {
        val strategies = setOf(strategy)
        val modes = mapOf(strategy to setOf(RunModeEnum.CASUAL))
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SELECT, mode = "CASUAL", strategyId = strategy), state(), strategies, modes))
        assertEquals("strategy-mode-mismatch", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SELECT, mode = "WILD", strategyId = strategy), state(), strategies, modes))
        assertEquals("strategy-not-allowlisted", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SELECT, mode = "CASUAL", strategyId = "unknown"), state(), strategies, modes))
        assertEquals("debug-run-duration-required-or-out-of-range", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SET_DEBUG_RUN, enabled = true), state(), strategies, modes))
        assertEquals("debug-run-duration-required-or-out-of-range", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SET_DEBUG_RUN, enabled = true, minutes = 31), state(), strategies, modes))
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SET_DEBUG_RUN, enabled = true, minutes = 10), state(), strategies, modes))
    }

    @Test
    fun `resume requires paused and token but accepts a live game while start stays fenced`() {
        val strategies = setOf(strategy)
        val modes = mapOf(strategy to setOf(RunModeEnum.CASUAL))
        val live = state(paused = true, working = true, gameAlive = true, session = true, war = true, matchmaking = true)
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.RESUME), live, strategies, modes))
        assertEquals("paused-required", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.RESUME), state(paused = false, gameAlive = true), strategies, modes))
        assertEquals("state-token-mismatch", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.RESUME, token = "stale"), live, strategies, modes))
        assertEquals("game-alive", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.START), state(gameAlive = true), strategies, modes))
    }

    @Test
    fun `select deck slot is validated and reset stats needs confirm plus idle fence`() {
        val strategies = setOf(strategy)
        val modes = mapOf(strategy to setOf(RunModeEnum.CASUAL))
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SELECT, mode = "CASUAL", strategyId = strategy, deckSlot = 1), state(), strategies, modes))
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SELECT, mode = "CASUAL", strategyId = strategy, deckSlot = 9), state(), strategies, modes))
        assertEquals("deck-slot-out-of-range", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SELECT, mode = "CASUAL", strategyId = strategy, deckSlot = 0), state(), strategies, modes))
        assertEquals("deck-slot-out-of-range", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.SELECT, mode = "CASUAL", strategyId = strategy, deckSlot = 10), state(), strategies, modes))
        assertEquals("reset-stats-confirm-required", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.RESET_STATS), state(), strategies, modes))
        assertEquals("reset-stats-confirm-required", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.RESET_STATS, enabled = false), state(), strategies, modes))
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.RESET_STATS, enabled = true), state(), strategies, modes))
        assertEquals("game-alive", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.RESET_STATS, enabled = true), state(gameAlive = true), strategies, modes))
        assertEquals("paused-required", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.RESET_STATS, enabled = true), state(paused = false), strategies, modes))
    }

    @Test
    fun `check update is token guarded without idle fence and version log ops are safe ui`() {
        val unsafe = state(paused = false, working = true, gameAlive = true, session = true, war = true, matchmaking = true, terminal = true)
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.CHECK_UPDATE), unsafe, emptySet(), emptyMap()))
        assertEquals("state-token-mismatch", BetaControlCommandPolicy.evaluate(request(BetaControlOperation.CHECK_UPDATE, token = "stale"), unsafe, emptySet(), emptyMap()))
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.OPEN_VERSION, token = ""), unsafe, emptySet(), emptyMap()))
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.CLEAR_LOG, token = ""), unsafe, emptySet(), emptyMap()))
    }

    @Test
    fun `pause and state are available without weakening mutation fences`() {
        val unsafe = state(paused = false, working = true, gameAlive = true, session = true, war = true, matchmaking = true, terminal = true)
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.PAUSE, token = ""), unsafe, emptySet(), emptyMap()))
        assertNull(BetaControlCommandPolicy.evaluate(request(BetaControlOperation.GET_STATE, token = ""), unsafe, emptySet(), emptyMap()))
    }
}
