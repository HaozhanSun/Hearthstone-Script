package club.xiaojiawei.hsscript.status

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BetaPowerLogNoProgressRestartPolicyTest {

    @Test
    fun `verified current gameplay is eligible after the watchdog decision`() {
        assertNull(BetaPowerLogNoProgressRestartPolicy.rejectionReason(snapshot(inWar = true)))
    }

    @Test
    fun `manual pause queue and non beta remain hard vetoes`() {
        assertEquals(
            "manual-pause",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(snapshot(paused = true)),
        )
        assertEquals(
            "active-matchmaking",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(snapshot(activeMatchmaking = true)),
        )
        assertEquals(
            "non-beta-channel",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(snapshot(betaChannel = false)),
        )
    }

    @Test
    fun `stale or changed Power log lineage and PID or HWND veto restart`() {
        assertEquals(
            "power-log-not-current-session",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(snapshot(powerLogCurrentSession = false)),
        )
        assertEquals(
            "power-log-lineage-changed",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(
                snapshot(currentPowerLogPath = "new/Power.log"),
            ),
        )
        assertEquals(
            "game-process-changed",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(snapshot(currentPid = 222L)),
        )
        assertEquals(
            "game-window-unverified",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(snapshot(currentWindowVerified = false)),
        )
    }

    @Test
    fun `verified terminal proof may recover but unverified terminal proof cannot`() {
        assertEquals(
            "terminal-proof-missing",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(
                snapshot(inWar = false, terminalState = true, verifiedTerminalEvidence = false),
            ),
        )
        assertNull(
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(
                snapshot(inWar = false, terminalState = true, verifiedTerminalEvidence = true),
            ),
        )
    }

    @Test
    fun `mandatory rank surrender and missing process remain fail closed`() {
        assertEquals(
            "mandatory-rank-surrender",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(
                snapshot(mandatoryRankSurrenderPending = true),
            ),
        )
        assertEquals(
            "game-process-missing",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(snapshot(currentPid = null)),
        )
        assertEquals(
            null,
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(
                snapshot(mandatoryRankSurrenderPending = true, mulligan = true),
            ),
            "only the exact current-session Mulligan exception may reach bounded recovery",
        )
    }

    @Test
    fun `current gameplay or verified terminal proof supersedes stale matchmaking intent at policy boundary`() {
        assertNull(
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(
                snapshot(inWar = true, activeMatchmaking = false),
            ),
        )
        assertNull(
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(
                snapshot(inWar = false, terminalState = true, verifiedTerminalEvidence = true, activeMatchmaking = false),
            ),
        )
        assertEquals(
            "active-matchmaking",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(
                snapshot(inWar = false, activeMatchmaking = true),
            ),
        )
    }

    @Test
    fun `active queue remains a hard veto even when the watchdog reached its timeout`() {
        assertEquals(
            "active-matchmaking",
            BetaPowerLogNoProgressRestartPolicy.rejectionReason(
                snapshot(inWar = false, activeMatchmaking = true),
            ),
        )
    }

    private fun snapshot(
        betaChannel: Boolean = true,
        working: Boolean = true,
        paused: Boolean = false,
        replaying: Boolean = false,
        activeMatchmaking: Boolean = false,
        mandatoryRankSurrenderPending: Boolean = false,
        mulligan: Boolean = false,
        currentPid: Long? = 33720L,
        expectedPid: Long? = 33720L,
        currentWindowVerified: Boolean = true,
        powerLogCurrentSession: Boolean = true,
        currentPowerLogPath: String? = "run/Power.log",
        expectedPowerLogPath: String? = "run/Power.log",
        inWar: Boolean = true,
        terminalState: Boolean = false,
        verifiedTerminalEvidence: Boolean = false,
    ) = BetaPowerLogNoProgressRestartPolicy.Snapshot(
        betaChannel = betaChannel,
        working = working,
        paused = paused,
        replaying = replaying,
        activeMatchmaking = activeMatchmaking,
        mandatoryRankSurrenderPending = mandatoryRankSurrenderPending,
        mulligan = mulligan,
        currentPid = currentPid,
        expectedPid = expectedPid,
        currentWindowVerified = currentWindowVerified,
        powerLogCurrentSession = powerLogCurrentSession,
        currentPowerLogPath = currentPowerLogPath,
        expectedPowerLogPath = expectedPowerLogPath,
        inWar = inWar,
        terminalState = terminalState,
        verifiedTerminalEvidence = verifiedTerminalEvidence,
    )
}
