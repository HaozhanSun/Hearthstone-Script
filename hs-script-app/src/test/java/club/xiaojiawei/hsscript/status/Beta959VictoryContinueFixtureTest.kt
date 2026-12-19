package club.xiaojiawei.hsscript.status

import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Replay the preserved v959 screen without touching a running client. */
class Beta959VictoryContinueFixtureTest {
    private fun fixture() = requireNotNull(
        javaClass.getResourceAsStream("/offline-ocr/result-flow/beta-v959-stuck-victory/victory-continue.png"),
    ).use { stream ->
        val bytes = stream.readBytes()
        assertEquals("bf3f08bc2ee14d42c8ea3592a46caefe0bdf58a292202a0fc4fe4415a7ab5992",
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        ImageIO.read(bytes.inputStream())
    }

    @Test
    fun `preserved result frame reaches classification only with current terminal proof`() {
        val image = fixture()
        assertEquals("RESULT", UpstreamScreenStateRecovery.classifyImageForResultFixture(image),
            ScreenStateRecovery.resultVisualEvidenceForFixture(image))
        assertFalse(ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
            image, currentSessionReady = true, authoritativeTerminalProof = true,
        ))
        assertTrue(ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
            image, currentSessionReady = true, authoritativeTerminalProof = false,
        ))
        assertTrue(ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
            image, currentSessionReady = true, inWar = true, authoritativeTerminalProof = true,
        ))
        assertTrue(ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
            image, currentSessionReady = true, queueVisible = true, authoritativeTerminalProof = true,
        ))
        assertTrue(ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
            image, currentSessionReady = true, recentActiveScreen = true, authoritativeTerminalProof = true,
        ))
        assertTrue(ScreenStateRecovery.betaCandidateOcrSkippedForCapturedFrameForTest(
            image, currentSessionReady = true, shortEntryGuard = true, authoritativeTerminalProof = true,
        ))
    }

    @Test
    fun `nearby banner measurements do not authorize the new result profile`() {
        assertTrue(ResultPageEvidencePolicy.looksLikeResultVisual(0.03955, 0.43992, 0.16059, 0.47274))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.03955, 0.43992, 0.16059, 0.60))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.03955, 0.43992, 0.30, 0.47274))
        assertFalse(ResultPageEvidencePolicy.looksLikeResultVisual(0.010, 0.43992, 0.16059, 0.47274))
    }
}
