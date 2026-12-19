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
        val remainingOps = Files.readString(moduleRoot.resolve("src/main/java/club/xiaojiawei/hsscript/status/BetaControlRemainingOps.kt"))
        // Consumer callbacks are split across the watcher and the remaining-ops
        // delegate (e.g. betaControlResetStatistics); guard the union.
        val consumer = watcher + remainingOps
        val controller = Files.readString(moduleRoot.resolve("src/main/java/club/xiaojiawei/hsscript/controller/javafx/MainController.kt"))
        assertTrue(watcher.contains("BetaControlCommandPolicy.evaluate"))
        assertTrue(watcher.contains("WindowUtil.getController(WindowEnum.MAIN) as? MainController"))
        assertTrue(watcher.contains("Platform.runLater"))
        assertTrue(watcher.contains("seenRequestIds"))
        assertTrue(watcher.contains("operation-outcome-unknown"))
        for (callback in listOf("betaControlSelect", "betaControlSaveDefaultDeck", "betaControlSetAutoStart", "betaControlSetDebugRun", "betaControlSetSchedulePriority", "applyScheduleRule", "betaControlResume", "betaControlCheckUpdate", "betaControlResetStatistics", "betaControlOpenVersion", "betaControlClearLog", "betaControlOpenSettingsTab", "applySetConfig", "applyTimeCrud", "statisticsSummaryPayload", "applyStatisticsFilter", "refreshSettingsUiIfOpen", "refreshTimeUiIfOpen", "BetaControlConfigAllowlist", "BetaControlTimeModel", "storeFileLogLevel")) {
            assertTrue(consumer.contains(callback), "missing consumer callback $callback")
        }
        for (callback in listOf("betaControlSelect", "betaControlSaveDefaultDeck", "betaControlSetAutoStart", "betaControlSetDebugRun", "betaControlSetSchedulePriority", "betaControlShowLog", "betaControlHideLog", "betaControlOpenSettings", "betaControlOpenStatistics", "betaControlOpenTimeSettings", "betaControlResume", "betaControlCheckUpdate", "betaControlResetStatistics", "betaControlOpenVersion", "betaControlClearLog", "betaControlOpenSettingsTab")) {
            assertTrue(controller.contains(callback), "missing controller-owned action $callback")
        }
        val versionListener = Files.readString(moduleRoot.resolve("src/main/java/club/xiaojiawei/hsscript/listener/VersionListener.kt"))
        val asyncCheck = versionListener.substringAfter("fun checkVersionAsync()").substringBefore("private val updatingProperty")
        assertTrue(asyncCheck.contains("EXTRA_THREAD_POOL.submit"), "check update must dispatch async")
        assertTrue(asyncCheck.contains("checkVersion()"), "async dispatch must run the check")
        assertFalse(asyncCheck.contains("asyncDownload"), "check update must never download")
        assertFalse(asyncCheck.contains("execUpdate"), "check update must never execute an update")
        assertTrue(watcher.contains("effectiveDeckSlot"))
        assertTrue(watcher.contains("globalDeckSlot"))
        assertTrue(watcher.contains("debugRunRefusalReason"))
        assertTrue(watcher.contains("updateChecking"))
        assertFalse(consumer.contains("MouseUtil"))
        assertFalse(consumer.contains("ProcessBuilder"))
        assertFalse(consumer.contains("Runtime.getRuntime"))
        assertFalse(consumer.contains("OperateEnum"))
        assertFalse(consumer.contains("SHUTDOWN"))
    }
}
