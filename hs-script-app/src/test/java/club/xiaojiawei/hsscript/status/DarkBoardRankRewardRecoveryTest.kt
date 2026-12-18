package club.xiaojiawei.hsscript.status

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DarkBoardRankRewardRecoveryTest {
    @Test
    fun `v970 defeat reward observations reach bounded rank continuation`() {
        val frames = listOf(
            listOf(0.040, 0.484, 0.682, 0.445),
            listOf(0.040, 0.534, 0.692, 0.419),
        )
        frames.forEach { (continueBand, lowSaturation, centerDark, warm) ->
            val observation = assertNotNull(ResultPageEvidencePolicy.fastVisualObservation(
                continueBand, lowSaturation, centerDark, warm,
            ))
            assertTrue(observation.rankProgressVisible)
            assertEquals(
                PostResultRankProgressPolicy.Action.CONTINUE,
                PostResultRankProgressPolicy.decide(
                    observation.rankProgressVisible, true, true, 0,
                ),
            )
            assertEquals(
                PostResultRankProgressPolicy.Action.WAIT_FOR_AUTHORIZED_CAPTURE,
                PostResultRankProgressPolicy.decide(
                    observation.rankProgressVisible, false, true, 0,
                ),
            )
            assertEquals(
                PostResultRankProgressPolicy.Action.WAIT_FOR_AUTHORIZED_CAPTURE,
                PostResultRankProgressPolicy.decide(
                    observation.rankProgressVisible, true, false, 0,
                ),
            )
        }
    }

    @Test
    fun `dark board or continue alone cannot authorize rank continuation`() {
        assertNull(ResultPageEvidencePolicy.fastVisualObservation(0.010, 0.50, 0.69, 0.43))
        for ((lowSaturation, centerDark, warm) in listOf(
            listOf(0.20, 0.69, 0.43),
            listOf(0.50, 0.90, 0.43),
            listOf(0.50, 0.69, 0.05),
        )) {
            val observation = assertNotNull(ResultPageEvidencePolicy.fastVisualObservation(
                0.040, lowSaturation, centerDark, warm,
            ))
            assertFalse(observation.rankProgressVisible)
            assertEquals(
                PostResultRankProgressPolicy.Action.NOT_APPLICABLE,
                PostResultRankProgressPolicy.decide(observation.rankProgressVisible, true, true, 0),
            )
        }
    }

    @Test
    fun `live game fence remains stronger than a terminal looking screen`() {
        val watchdog = BetaCandidateScreenWatchdog()
        val snapshot = BetaCandidateScreenWatchdog.Snapshot(
            nowMs = 0, screen = "RANK_PROGRESS_CONTINUATION", confidence = 93,
            captureConfirmed = true, foregroundConfirmed = true, pid = 123,
            hwnd = "window", working = true, paused = false, inWar = true,
            mulligan = false, terminal = true, currentSessionReady = true,
            authoritativeTerminalProof = true, noActiveMatchmakingEvidence = true,
        )
        assertEquals(BetaCandidateScreenWatchdog.Action.DEFER_ACTIVE_GAME, watchdog.observe(snapshot).action)
    }
}
