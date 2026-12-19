package club.xiaojiawei.hsscript.listener.log

import club.xiaojiawei.hsscript.status.BetaScreenRecoveryService
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PowerLogListenerTest {

    @Test
    fun currentCreateGameBindingCancelsPreSessionMissingGameDeadline() {
        // Root cause of the Stable failure: the pre-session missing-game
        // deadline is an exact-Beta recovery mechanism. acceptHandoff arms
        // it only when identityToken(RELEASE_CHANNEL) == "beta", and
        // onCurrentGameSessionBound likewise only cancels on Beta. On
        // Stable/RC builds no deadline is ever armed, so asserting
        // scheduled==true was a Beta-checkout assumption, not a race.
        // Assert the exact per-channel contract instead.
        val exactBeta = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta"
        val now = System.currentTimeMillis()
        BetaScreenRecoveryService.markStartupRequested("power-log-bind-test", now)
        try {
            assertTrue(BetaScreenRecoveryService.acceptMissingGameRecoveryHandoffForTest(now))
            assertEquals(
                exactBeta,
                BetaScreenRecoveryService.missingGameRecoveryDeadlineScheduledForTest(),
                "only exact Beta arms the pre-session missing-game deadline",
            )

            PowerLogListener.observeCurrentGameTerminalEvidenceLine(
                "D 08:00:00.000 PowerTaskList.DebugPrintPower() - CREATE_GAME",
            )

            assertFalse(
                BetaScreenRecoveryService.missingGameRecoveryDeadlineScheduledForTest(),
                "a bound current-session game must disarm the pre-session missing-client timer",
            )
        } finally {
            BetaScreenRecoveryService.markStartupRequested("power-log-bind-test-cleanup", now + 1L)
        }
    }

    @Test
    fun `active create game without terminal playstate is replayable`() {
        assertTrue(
            PowerLogListener.hasUnfinishedGame(
                sequenceOf(
                    "CREATE_GAME",
                    "TAG_CHANGE Entity=GameEntity tag=STEP value=MAIN_ACTION",
                ),
            ),
        )
    }

    @Test
    fun `completed game is not replayed`() {
        assertFalse(
            PowerLogListener.hasUnfinishedGame(
                sequenceOf(
                    "CREATE_GAME",
                    "TAG_CHANGE Entity=1 tag=PLAYSTATE value=PLAYING",
                    "TAG_CHANGE Entity=1 tag=PLAYSTATE value=WON",
                ),
            ),
        )
    }

    @Test
    fun `terminal loss tail remains fenced until a later create game`() {
        assertFalse(
            PowerLogListener.hasUnfinishedGame(
                sequenceOf(
                    "CREATE_GAME",
                    "TAG_CHANGE Entity=1 tag=PLAYSTATE value=LOST",
                    "TAG_CHANGE Entity=GameEntity tag=STEP value=FINAL_GAMEOVER",
                    "TAG_CHANGE Entity=1 tag=PLAYSTATE value=LOST",
                ),
            ),
            "terminal tail traffic must not reopen an old game for replay",
        )
    }

    @Test
    fun `new create game reopens replay only after a terminal loss`() {
        assertTrue(
            PowerLogListener.hasUnfinishedGame(
                sequenceOf(
                    "CREATE_GAME",
                    "TAG_CHANGE Entity=1 tag=PLAYSTATE value=LOST",
                    "CREATE_GAME",
                    "TAG_CHANGE Entity=GameEntity tag=STEP value=MAIN_ACTION",
                ),
            ),
            "a new CREATE_GAME, not tail traffic, opens the next replayable game",
        )
    }

    @Test
    fun `a later create game reopens replay after an earlier completed game`() {
        assertTrue(
            PowerLogListener.hasUnfinishedGame(
                sequenceOf(
                    "CREATE_GAME",
                    "TAG_CHANGE Entity=1 tag=PLAYSTATE value=WON",
                    "CREATE_GAME",
                    "TAG_CHANGE Entity=1 tag=PLAYSTATE value=PLAYING",
                ),
            ),
        )
    }

    @Test
    fun `recovery starts at the newest unfinished game instead of byte zero`() {
        val log = Files.createTempFile("power-recovery", ".log")
        try {
            Files.writeString(
                log,
                "CREATE_GAME old\n" +
                    "TAG_CHANGE Entity=1 tag=PLAYSTATE value=WON\n" +
                    "CREATE_GAME current\n" +
                    "TAG_CHANGE Entity=1 tag=PLAYSTATE value=PLAYING\n",
            )
            val expected = "CREATE_GAME old\n".toByteArray(Charsets.UTF_8).size.toLong() +
                "TAG_CHANGE Entity=1 tag=PLAYSTATE value=WON\n".toByteArray(Charsets.UTF_8).size
            assertEquals(expected, PowerLogListener.unfinishedGameStartOffset(log.toString()))
        } finally {
            Files.deleteIfExists(log)
        }
    }
}
