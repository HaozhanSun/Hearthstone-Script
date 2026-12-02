package club.xiaojiawei.hsscript.status

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BetaUiCommandPolicyTest {
    private fun request(operation: String = BetaUiCommandPolicy.SHOW_LOG, pid: Long = 44, deployment: String = "beta|abc") =
        BetaUiCommandRequest("req-1", operation, pid, deployment, 5000)

    @Test
    fun `only the two read-only Beta window commands are allowed for exact identity`() {
        for (operation in listOf(BetaUiCommandPolicy.SHOW_LOG, BetaUiCommandPolicy.CAPTURE_WINDOW)) {
            assertNull(BetaUiCommandPolicy.validate(request(operation), 44, "beta|abc", 4999))
        }
        assertEquals("operation-not-allowlisted", BetaUiCommandPolicy.validate(request("CLICK_GAME"), 44, "beta|abc", 4999))
        assertEquals("process-id-mismatch", BetaUiCommandPolicy.validate(request(pid = 43), 44, "beta|abc", 4999))
        assertEquals("deployment-id-mismatch", BetaUiCommandPolicy.validate(request(deployment = "old"), 44, "beta|abc", 4999))
        assertEquals("request-expired", BetaUiCommandPolicy.validate(request(), 44, "beta|abc", 5001))
    }
}
