package club.xiaojiawei.hsscript.status

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BetaControlCommandConsumerIntegrationTest {
    @Test
    fun `production consumer stays on controller and policy paths`() {
        val workingDirectory = Path.of("").toAbsolutePath().normalize()
        val moduleRoot = sequenceOf(
            workingDirectory,
            workingDirectory.resolve("hs-script-app"),
            workingDirectory.parent?.resolve("hs-script-app"),
        ).filterNotNull().firstOrNull { Files.isDirectory(it.resolve("src")) }
            ?: error("hs-script-app module root was not found from $workingDirectory")
        val watcher = Files.readString(moduleRoot.resolve("src/main/java/club/xiaojiawei/hsscript/status/BetaControlCommandWatcher.kt"))
        val controller = Files.readString(moduleRoot.resolve("src/main/java/club/xiaojiawei/hsscript/controller/javafx/MainController.kt"))
        assertTrue(watcher.contains("BetaControlCommandPolicy.evaluate"))
        assertTrue(watcher.contains("WindowUtil.getController(WindowEnum.MAIN) as? MainController"))
        assertTrue(watcher.contains("Platform.runLater"))
        assertTrue(watcher.contains("seenRequestIds"))
        assertTrue(watcher.contains("operation-outcome-unknown"))
        for (callback in listOf("betaControlSelect", "betaControlSaveDefaultDeck", "betaControlSetAutoStart", "betaControlSetDebugRun", "betaControlSetSchedulePriority", "applyScheduleRule")) {
            assertTrue(watcher.contains(callback), "missing consumer callback $callback")
        }
        for (callback in listOf("betaControlSelect", "betaControlSaveDefaultDeck", "betaControlSetAutoStart", "betaControlSetDebugRun", "betaControlSetSchedulePriority", "betaControlShowLog", "betaControlHideLog", "betaControlOpenSettings", "betaControlOpenStatistics", "betaControlOpenTimeSettings")) {
            assertTrue(controller.contains(callback), "missing controller-owned action $callback")
        }
        assertFalse(watcher.contains("MouseUtil"))
        assertFalse(watcher.contains("ProcessBuilder"))
        assertFalse(watcher.contains("Runtime.getRuntime"))
    }
}
