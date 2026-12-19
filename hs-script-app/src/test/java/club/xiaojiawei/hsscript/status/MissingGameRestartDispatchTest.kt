package club.xiaojiawei.hsscript.status

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MissingGameRestartDispatchTest {
    @Test
    fun `completed serialized restart rearms only from its completion callback`() {
        var completion: (() -> Unit)? = null
        var rearmed = 0
        val result = MissingGameRestartDispatch.dispatch(
            channel = "beta",
            stillAuthorized = { true },
            gameAlive = { false },
            requestRestart = { _, callback ->
                completion = callback
                true
            },
            onRestartCompleted = { rearmed++ },
        )

        assertEquals(MissingGameRestartDispatch.Result.RESTART_REQUESTED, result)
        assertEquals(0, rearmed, "a restart request is not a new generation until close completes")
        completion!!.invoke()
        assertEquals(1, rearmed)
    }

    @Test
    fun `denied or failed restart cannot rearm a missing-client generation`() {
        var rearmed = 0
        val denied = MissingGameRestartDispatch.dispatch(
            channel = "beta",
            stillAuthorized = { false },
            gameAlive = { false },
            requestRestart = { _, _ -> error("must not request a denied restart") },
            onRestartCompleted = { rearmed++ },
        )
        assertEquals(MissingGameRestartDispatch.Result.BLOCKED, denied)

        val liveGame = MissingGameRestartDispatch.dispatch(
            channel = "beta",
            stillAuthorized = { true },
            gameAlive = { true },
            requestRestart = { _, _ -> error("must not restart a live game") },
            onRestartCompleted = { rearmed++ },
        )
        assertEquals(MissingGameRestartDispatch.Result.BLOCKED, liveGame)

        val failed = MissingGameRestartDispatch.dispatch(
            channel = "beta",
            stillAuthorized = { true },
            gameAlive = { false },
            requestRestart = { _, _ -> false },
            onRestartCompleted = { rearmed++ },
        )
        assertEquals(MissingGameRestartDispatch.Result.BLOCKED, failed)
        assertEquals(0, rearmed)
    }

    @Test
    fun `release candidate cannot invoke the Beta forced restart`() {
        var restartRequests = 0
        var rearmed = 0
        val result = MissingGameRestartDispatch.dispatch(
            channel = "release-candidate",
            stillAuthorized = { true },
            gameAlive = { false },
            requestRestart = { _, _ ->
                restartRequests++
                true
            },
            onRestartCompleted = { rearmed++ },
        )

        assertEquals(MissingGameRestartDispatch.Result.BLOCKED, result)
        assertEquals(0, restartRequests, "RC must not invoke the Beta Core restart seam")
        assertEquals(0, rearmed, "RC must not re-arm the Beta missing-client generation")
    }

    @Test
    fun `Beta capability arm is ordered inside serialized restart before starter chain`() {
        val events = mutableListOf<String>()
        var completion: (() -> Unit)? = null
        val result = MissingGameRestartDispatch.dispatch(
            channel = "beta",
            stillAuthorized = { events += "authorize"; true },
            gameAlive = { false },
            beforeStarterChain = { events += "arm"; true },
            requestRestart = { beforeStarterChain, afterRestartCompleted ->
                events += "core-restart-requested"
                assertTrue(beforeStarterChain(), "the capability arm must run at the serialized boundary")
                events += "starter-chain"
                completion = afterRestartCompleted
                true
            },
            onRestartCompleted = { events += "generation-rearmed" },
        )

        assertEquals(MissingGameRestartDispatch.Result.RESTART_REQUESTED, result)
        assertEquals(
            listOf("authorize", "core-restart-requested", "arm", "starter-chain"),
            events,
            "no generation rearm may occur before the serialized restart completion",
        )
        completion!!.invoke()
        assertEquals(
            listOf("authorize", "core-restart-requested", "arm", "starter-chain", "generation-rearmed"),
            events,
        )
    }

    @Test
    fun `release candidate keeps the shared recovery executor`() {
        assertEquals(
            false,
            BetaScreenRecoveryService.missingGameRecoveryDispatchUsesDedicatedExecutorForTest("release-candidate"),
            "RC must retain the prior shared-pool dispatch behavior",
        )
    }
}
