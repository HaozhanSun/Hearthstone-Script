package club.xiaojiawei.hsscript.status.surrender

import club.xiaojiawei.hsscript.status.DebugRunLease
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import java.nio.file.Files
import java.nio.file.Path

class NeverSurrenderPolicyTest {

    @Test
    fun `mandatory rank barrier suppresses Never Surrender continue after capture failure`() {
        SurrenderPolicy.resetForNewGame()
        MulliganRankDispatchBarrier.resetForTest()
        MandatoryRankSurrenderGuard.resetForTest()
        try {
            val ticket = MulliganRankDispatchBarrier.beginCurrentGame()
            assertNotNull(MulliganRankDispatchBarrier.requireSurrender(ticket))

            // This is the live failure shape: rank 9 already requested the
            // mandatory surrender, but the settings capture then failed.
            // Never Surrender must not turn the later turn callback into a
            // generic CONTINUE decision.
            assertTrue(SurrenderPolicy.mandatoryRankSurrenderPending())
            assertFalse(SurrenderPolicy.currentRankContinueAuthorized())

            // Completing the mandatory recovery is the only transition that
            // removes the fence; a fresh game reset must also clear it.
            MulliganRankDispatchBarrier.completeSurrender()
            assertFalse(SurrenderPolicy.mandatoryRankSurrenderPending())
        } finally {
            MandatoryRankSurrenderGuard.resetForTest()
            MulliganRankDispatchBarrier.resetForTest()
            SurrenderPolicy.resetForNewGame()
        }
    }

    @Test
    fun `setting is effective only for beta-derived channels`() {
        assertTrue(NeverSurrenderPolicy.enabledForChannel("beta", true))
        assertTrue(NeverSurrenderPolicy.enabledForChannel(" BETA ", true))
        assertTrue(NeverSurrenderPolicy.enabledForChannel("release-candidate", true))
        assertFalse(NeverSurrenderPolicy.enabledForChannel("stable", true))
        assertFalse(NeverSurrenderPolicy.enabledForChannel("unknown", true))
        assertFalse(NeverSurrenderPolicy.enabledForChannel("beta", false))
    }

    @Test
    fun `rank seven remains fail closed instead of being played when never surrender is enabled`() {
        assertTrue(NeverSurrenderPolicy.rankIsIneligible(7))
        assertTrue(NeverSurrenderPolicy.rankIsIneligible(233))
        assertTrue(NeverSurrenderPolicy.rankIsIneligible(0))
        assertFalse(NeverSurrenderPolicy.rankIsIneligible(5))
        assertFalse(NeverSurrenderPolicy.rankIsIneligible(10))
        assertTrue(SurrenderPolicy.evaluateCurrentRank(7)!!.shouldSurrender)
    }

    @Test
    fun `active thirty-minute debug watchdog and Never Surrender cannot authorize rank eight or unknown`() {
        val watchdogLease = DebugRunLease(
            maxDurationMillis = 30 * 60 * 1_000L,
            nanoTime = { 1L },
            wallClockMillis = { 1_000L },
        )
        assertEquals(DebugRunLease.State.ACTIVE, watchdogLease.enable().state)
        assertTrue(NeverSurrenderPolicy.enabledForChannel("beta", setting = true))
        assertFalse(NeverSurrenderPolicy.shouldBlock(enabled = true, mandatoryRank = true))

        val now = System.currentTimeMillis()
        val rankEight = CurrentRankDetector.Detection(
            rank = 8,
            tier = CurrentRankDetector.RankTier.DIAMOND,
            ocrText = "8",
            confidence = 0.99,
            captureBounds = java.awt.Rectangle(5, 6, 80, 90),
            provider = "PADDLEX",
            capturedAtMs = now,
            agreementCount = 1,
        )
        try {
            val rankEightDecision = SurrenderPolicy.evaluateMulliganRankEvidence(
                detection = rankEight,
                actualMode = "GAMEPLAY",
                inWar = true,
                nowMs = now,
                persistentStreakDecision = null,
            )
            assertEquals("current-rank-not-5-or-10", rankEightDecision?.ruleId)
            assertTrue(rankEightDecision?.shouldSurrender == true)
            assertFalse(SurrenderPolicy.currentRankContinueAuthorized())

            SurrenderPolicy.resetForNewGame()
            SurrenderPolicy.forceRankInspectionLatchForTest(completed = false, authorized = false, attempts = 3)
            val unknownDecision = SurrenderPolicy.evaluateMulliganRankEvidence(
                detection = null,
                actualMode = "GAMEPLAY",
                inWar = true,
                nowMs = now,
                persistentStreakDecision = null,
            )
            assertEquals("rank-ocr-unresolved", unknownDecision?.ruleId)
            assertTrue(unknownDecision?.shouldSurrender == true)
            assertFalse(SurrenderPolicy.currentRankContinueAuthorized())
        } finally {
            SurrenderPolicy.resetForNewGame()
        }
    }

    @Test
    fun `mandatory rank rules are exempt from the ordinary never surrender kill switch`() {
        assertTrue(NeverSurrenderPolicy.isMandatoryRankRule("current-rank-not-5-or-10"))
        assertTrue(NeverSurrenderPolicy.isMandatoryRankRule("current-rank-is-not-silver-target"))
        assertTrue(NeverSurrenderPolicy.isMandatoryRankRule("rank-ocr-unresolved"))
        assertFalse(NeverSurrenderPolicy.isMandatoryRankRule("opponent-hero-not-original"))
        assertTrue(NeverSurrenderPolicy.isMandatoryRankDispatch("current-rank", "rank-ocr-unresolved"))
        assertTrue(
            NeverSurrenderPolicy.isMandatoryRankDispatch(
                "mulligan-rank-preflight",
                "current-rank-not-5-or-10",
            ),
        )
        assertFalse(NeverSurrenderPolicy.isMandatoryRankDispatch("opponent-hero", "rank-ocr-unresolved"))
        assertFalse(NeverSurrenderPolicy.isMandatoryRankDispatch("mulligan-rank-preflight", "opponent-hero-not-original"))
        assertFalse(NeverSurrenderPolicy.shouldBlock(enabled = true, mandatoryRank = true))
        assertTrue(NeverSurrenderPolicy.shouldBlock(enabled = true, mandatoryRank = false))
        assertFalse(NeverSurrenderPolicy.shouldBlock(enabled = false, mandatoryRank = false))
        assertFalse(NeverSurrenderPolicy.blockSurrender("rank-policy", mandatoryRank = true))
    }

    @Test
    fun `streak guard thresholds retain seven-concession block and five-win surrender semantics`() {
        val surrenderGuard = SurrenderPolicy.evaluatePersistentStreakGuard(
            PersistentStreakSnapshot(consecutiveSurrenders = 7, consecutiveWins = 0),
        )
        val winGuard = SurrenderPolicy.evaluatePersistentStreakGuard(
            PersistentStreakSnapshot(consecutiveSurrenders = 0, consecutiveWins = 5),
        )
        assertTrue(surrenderGuard?.reason?.contains("threshold=7") == true)
        assertTrue(winGuard?.reason?.contains("threshold=5") == true)
        assertFalse(SurrenderPolicy.persistentStreakDecision(
            PersistentStreakSnapshot(consecutiveSurrenders = 7, consecutiveWins = 0),
        )?.shouldSurrender == true)
        assertTrue(SurrenderPolicy.persistentStreakDecision(
            PersistentStreakSnapshot(consecutiveSurrenders = 0, consecutiveWins = 5),
        )?.shouldSurrender == true)
    }

    @Test
    fun `never surrender cannot bypass seven-concession surrender block`() {
        val decision = SurrenderPolicy.persistentStreakDecision(
            PersistentStreakSnapshot(consecutiveSurrenders = 7, consecutiveWins = 0),
        )!!

        assertFalse(decision.shouldSurrender)
        assertTrue(decision.blocksAutomaticSurrender)
        assertTrue(
            SurrenderPolicy.applyNeverSurrenderStreakPolicy(decision, neverSurrenderEnabled = true)
                ?.blocksAutomaticSurrender == true,
        )
    }

    @Test
    fun `beta setting is visible and uses the persisted config switch`() {
        val root = repositoryRoot()
        val fxml = Files.readString(root.resolve("hs-script-app/src/main/resources/fxml/settings/strategySettings.fxml"))
        val configEnum = Files.readString(root.resolve("hs-script-app/src/main/java/club/xiaojiawei/hsscript/enums/ConfigEnum.kt"))
        val gameUtil = Files.readString(root.resolve("hs-script-app/src/main/java/club/xiaojiawei/hsscript/utils/GameUtil.kt"))
        assertTrue(fxml.contains("Never Surrender（永不投降）"))
        assertTrue(fxml.contains("beta=\"true\""))
        assertTrue(fxml.contains("config=\"NEVER_SURRENDER\""))
        assertTrue(fxml.contains("对方英雄非原皮投降"))
        assertTrue(fxml.contains("config=\"OPPONENT_HERO_NON_ORIGINAL_SURRENDER\""))
        val surrenderSectionStart = fxml.indexOf("text=\"投降\"")
        val toggleLabel = fxml.indexOf("对方英雄非原皮投降")
        val surrenderSectionEnd = fxml.indexOf("</TitledPane>", surrenderSectionStart)
        assertTrue(surrenderSectionStart >= 0)
        assertTrue(toggleLabel > surrenderSectionStart && toggleLabel < surrenderSectionEnd)
        assertTrue(configEnum.contains("NEVER_SURRENDER"))
        assertTrue(configEnum.contains("OPPONENT_HERO_NON_ORIGINAL_SURRENDER"))
        assertTrue(gameUtil.contains("NeverSurrenderPolicy.blockSurrender"))
    }

    @Test
    fun `temporary rank override is wired for beta-derived channels`() {
        val root = repositoryRoot()
        val surrenderPolicy = Files.readString(
            root.resolve("hs-script-app/src/main/java/club/xiaojiawei/hsscript/status/surrender/SurrenderPolicy.kt"),
        )
        assertTrue(
            surrenderPolicy.contains("betaBuild = BuildChannel.isBetaDerived(BuildInfo.RELEASE_CHANNEL)"),
            "RC must inherit the Beta temporary rank override; Stable must not",
        )
        assertFalse(
            surrenderPolicy.contains("betaBuild = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == \"beta\""),
        )
    }

    private fun repositoryRoot(): Path {
        val current = Path.of("").toAbsolutePath().normalize()
        return sequenceOf(current, current.parent)
            .first { Files.isRegularFile(it.resolve("release-channel.json")) }
    }
}
