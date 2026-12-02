package club.xiaojiawei.hsscript.status

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BetaUiCommandWatcherIntegrationTest {
    @Test
    fun `request ack binds pid deployment hwnd and exact Beta title`() {
        val root = Files.createTempDirectory("beta-ui-command-contract")
        try {
            val requestPath = BetaUiCommandWatcher.requestPath(root.toString())
            val responsePath = BetaUiCommandWatcher.responsePath(root.toString())
            Files.writeString(
                requestPath,
                "schema=1\nrequestId=abc\noperation=CAPTURE_WINDOW\nprocessId=7531\ndeploymentId=beta-deploy-hash\nexpiresAtEpochMs=9999999999999\n",
            )
            val request = BetaUiCommandCodec.parse(Files.readString(requestPath))
            assertEquals("CAPTURE_WINDOW", request.operation)
            assertEquals(7531, request.processId)
            assertEquals("beta-deploy-hash", request.deploymentId)
            assertNull(BetaUiCommandPolicy.validate(request, 7531, "beta-deploy-hash", 1))

            val ack = BetaUiCommandResponse("abc", true, "ok", 7531, "beta-deploy-hash", 0x1234, "hs-script-beta", "v4.16.889", "hs-script-app", "2026-12-02T01:02:29-08:00", "a".repeat(64))
            Files.writeString(responsePath, BetaUiCommandCodec.encode(ack))
            val fields = Files.readString(responsePath).lineSequence().mapNotNull { line ->
                val i = line.indexOf('='); if (i < 1) null else line.substring(0, i) to line.substring(i + 1)
            }.toMap()
            assertEquals("abc", fields["requestId"])
            assertEquals("true", fields["accepted"])
            assertEquals("7531", fields["processId"])
            assertEquals("beta-deploy-hash", fields["deploymentId"])
            assertEquals("4660", fields["hwnd"])
            assertEquals("hs-script-beta", fields["windowTitle"])
            assertEquals("v4.16.889", fields["buildVersion"])
            assertEquals("hs-script-app", fields["artifactId"])
            assertEquals("2026-12-02T01:02:29-08:00", fields["buildTimestampPacific"])
            assertEquals("a".repeat(64), fields["appJarSha256"])
            assertTrue(Files.isRegularFile(requestPath) && Files.isRegularFile(responsePath))
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
