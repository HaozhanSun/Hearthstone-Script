package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
}
