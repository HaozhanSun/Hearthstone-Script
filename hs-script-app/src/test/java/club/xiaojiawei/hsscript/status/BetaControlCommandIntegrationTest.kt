package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BetaControlCommandIntegrationTest {
    private val identity = BetaControlRuntimeIdentity("beta", "v", "t", "a", "d", "h")

    @Test
    fun `protocol roundtrip is exact and rejects extension fields`() {
        val request = BetaControlRequest("req-1", identity, 123, 2000, BetaControlOperation.SELECT, "state", "CASUAL", BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID, 2, null, null, "", null, "", "", "")
        assertEquals(request, BetaControlCommandCodec.parseRequest(BetaControlCommandCodec.encodeRequest(request)))
        assertFailsWith<IllegalArgumentException> {
            BetaControlCommandCodec.parseRequest(BetaControlCommandCodec.encodeRequest(request) + "arbitrary=code\n")
        }
    }

    @Test
    fun `schedule request fields are typed and state token is a CAS boundary`() {
        val request = BetaControlRequest("req-2", identity, 123, 2000, BetaControlOperation.SET_SCHEDULE_RULE, "state", "CASUAL", BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID, null, true, null, "preset", 2, "10:00", "11:00", "preset|2|WILD|old|10:00|11:00|true")
        val parsed = BetaControlCommandCodec.parseRequest(BetaControlCommandCodec.encodeRequest(request))
        assertEquals(RunModeEnum.CASUAL.name, parsed.runMode)
        assertEquals("preset|2|WILD|old|10:00|11:00|true", parsed.expectedRuleToken)
    }

    @Test
    fun `encoded response schedule snapshot is unambiguous JSON and preserves CAS token`() {
        val expectedRuleToken = "preset|2|CASUAL|strategy|10:00|11:00|true"
        val rows = listOf(
            mapOf(
                "presetId" to "preset", "ruleIndex" to 2, "runMode" to "CASUAL",
                "strategyId" to "strategy", "startTime" to "10:00", "endTime" to "11:00",
                "enabled" to true, "expectedRuleToken" to expectedRuleToken,
            ),
        )
        val snapshot = Base64.getEncoder().encodeToString(ObjectMapper().writeValueAsBytes(rows))
        val response = BetaControlCommandCodec.encodeResponse(
            BetaControlResponse(
                "req-3", true, "ok", identity,
                BetaControlSafeState("state", true, false, false, false, false, false, false, false, "CASUAL", "strategy", "Strategy", 2, false, "DISABLED", false, snapshot),
                123,
            ),
        )
        val encoded = response.lineSequence().single { it.startsWith("scheduleSnapshot=") }.substringAfter('=')
        val decoded = ObjectMapper().readTree(String(Base64.getDecoder().decode(encoded)))
        assertEquals(expectedRuleToken, decoded[0]["expectedRuleToken"].asText())
        assertEquals("CASUAL", decoded[0]["runMode"].asText())
    }

    @Test
    fun `encoded response reports effective and global deck plus update and refusal state`() {
        val state = BetaControlSafeState(
            "state", true, false, true, true, true, false, false, false,
            "CASUAL", "strategy", "Strategy", 5, false, "DISABLED", false, "",
            globalDeckSlot = 1, effectiveDeckSlot = 5, deckSlotSource = "strategy-default-deck-slot",
            debugRunRefusalReason = "Hard-cap watchdog could not be armed; Debug Run was refused.",
            debugRunEndEpochMillis = 123_456L, debugRunRemainingMillis = 60_000L,
            updateChecking = true, updateCanUpdate = true, updateLatestVersion = "v9",
            updateCheckResult = "checking", updateLastCheckedAtEpochMs = 99_000L,
        )
        val encoded = BetaControlCommandCodec.encodeResponse(BetaControlResponse("req-4", true, "ok", identity, state, 123))
        val fields = encoded.lineSequence().filter { it.contains('=') }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("5", fields["deckSlot"])
        assertEquals("5", fields["effectiveDeckSlot"])
        assertEquals("1", fields["globalDeckSlot"])
        assertEquals("strategy-default-deck-slot", fields["deckSlotSource"])
        assertEquals("true", fields["updateChecking"])
        assertEquals("v9", fields["updateLatestVersion"])
        assertEquals("checking", fields["updateCheckResult"])
        assertEquals("123456", fields["debugRunEndEpochMillis"])
        assertTrue(fields.getValue("debugRunRefusalReason").contains("refused"))
        // New operations roundtrip through the exact-field codec.
        for (operation in listOf(
            BetaControlOperation.RESUME, BetaControlOperation.CHECK_UPDATE,
            BetaControlOperation.RESET_STATS, BetaControlOperation.OPEN_VERSION,
            BetaControlOperation.CLEAR_LOG,
        )) {
            val request = BetaControlRequest("req-5", identity, 123, 2000, operation, "state", "", "", null, true, null, "", null, "", "", "")
            assertEquals(request, BetaControlCommandCodec.parseRequest(BetaControlCommandCodec.encodeRequest(request)))
        }
    }
}
