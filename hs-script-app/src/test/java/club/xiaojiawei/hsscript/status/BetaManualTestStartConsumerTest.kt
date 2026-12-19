package club.xiaojiawei.hsscript.status

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

class BetaManualTestStartConsumerTest {
    @Test
    fun `resume and pause commands use the existing MainController consumers`() {
        val workingDirectory = Path.of("").toAbsolutePath().normalize()
        val moduleRoot = sequenceOf(
            workingDirectory,
            workingDirectory.resolve("hs-script-app"),
            workingDirectory.parent?.resolve("hs-script-app"),
        ).filterNotNull().firstOrNull { Files.isDirectory(it.resolve("src")) }
            ?: error("hs-script-app module root was not found from $workingDirectory")
        val controller = Files.readString(moduleRoot.resolve(
            "src/main/java/club/xiaojiawei/hsscript/controller/javafx/MainController.kt",
        ))
        val watcher = Files.readString(moduleRoot.resolve(
            "src/main/java/club/xiaojiawei/hsscript/status/BetaSelectorCommandWatcher.kt",
        ))

        assertTrue(controller.contains("internal fun requestStartFromBetaManualTest(): Boolean = requestStart(\"beta-selector-manual-test\")"))
        assertTrue(controller.contains("internal fun requestPauseFromBetaManualTest(): Boolean = requestPause(\"beta-selector-manual-test\")"))
        assertTrue(controller.contains("ManualStartRecoveryPolicy.evaluate"))
        assertTrue(controller.contains("PauseStatus.setPauseReturn(false)"))
        assertTrue(controller.contains("Core.start(force = true)"))
        assertTrue(watcher.contains("WindowUtil.getController(WindowEnum.MAIN) as? MainController"))
        assertTrue(watcher.contains("reserveBetaManualTestStart"))
        assertTrue(watcher.contains("requestStartFromBetaManualTest"))
        assertTrue(watcher.contains("requestPauseFromBetaManualTest"))
    }
}
