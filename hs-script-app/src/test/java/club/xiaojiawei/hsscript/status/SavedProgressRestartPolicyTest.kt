package club.xiaojiawei.hsscript.status

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SavedProgressRestartPolicyTest {
    @Test
    fun `fresh saved progress modal accepts no-session or completed-session proof`() {
        val noSession = valid().copy(currentSessionReady = false)
        assertNull(SavedProgressRestartPolicy.rejectionReason(noSession))
        assertNull(
            SavedProgressRestartPolicy.rejectionReason(
                noSession.copy(currentSessionReady = true, authoritativeCompleteProof = true),
            ),
        )
    }

    @Test
    fun `active state and insufficient capture authority veto saved progress recovery`() {
        val base = valid()
        val vetoes = listOf(
            base.copy(inWar = true) to "active-game",
            base.copy(currentSessionReady = true, authoritativeCompleteProof = false) to
                "current-session-without-complete-proof",
            base.copy(noActiveMatchmakingEvidence = false) to "active-matchmaking-evidence",
            base.copy(paused = true) to "manual-pause",
            base.copy(mulligan = true) to "mulligan",
            base.copy(captureConfirmed = false) to "fresh-authorized-capture-missing",
            base.copy(foregroundConfirmed = false) to "fresh-authorized-capture-missing",
            base.copy(pidAndHwndPresent = false) to "fresh-authorized-capture-missing",
            base.copy(currentWindowVerified = false) to "current-window-unverified",
            base.copy(screen = "DECK_SELECTION") to "saved-progress-screen-missing",
        )
        vetoes.forEach { (snapshot, expected) ->
            assertEquals(expected, SavedProgressRestartPolicy.rejectionReason(snapshot))
        }
    }

    private fun valid() = SavedProgressRestartPolicy.Snapshot(
        screen = SavedProgressRestartPolicy.SCREEN,
        currentSessionReady = true,
        authoritativeCompleteProof = true,
        noActiveMatchmakingEvidence = true,
        inWar = false,
        mulligan = false,
        working = true,
        paused = false,
        captureConfirmed = true,
        foregroundConfirmed = true,
        pidAndHwndPresent = true,
        currentWindowVerified = true,
    )
}
