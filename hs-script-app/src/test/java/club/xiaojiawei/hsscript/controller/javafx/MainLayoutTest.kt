package club.xiaojiawei.hsscript.controller.javafx

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class MainLayoutTest {

    @Test
    fun `hiding log keeps control pane and footer visible`() {
        val fxmlUrl = requireNotNull(MainLayoutTest::class.java.getResource("/fxml/main.fxml"))
        val fxmlPath = Path.of(fxmlUrl.toURI())
        val fxml = Files.readString(fxmlPath)
        val controlStart = fxml.indexOf("<TitledPane text=\"控制\"")
        val logStart = fxml.indexOf("<TitledPane text=\"日志\"")
        val footerStart = fxml.indexOf("fx:id=\"versionText\"")
        assertTrue(controlStart >= 0)
        assertTrue(logStart > controlStart)
        assertTrue(footerStart in (controlStart + 1) until logStart,
            "version footer must remain inside the control pane")

        val appModuleRoot = fxmlPath.parent.parent.parent.parent
        val controller = Files.readString(
            appModuleRoot.resolve("src/main/java/club/xiaojiawei/hsscript/controller/javafx/MainController.kt"),
        )
        assertTrue(controller.contains("accordion.expandedPane = titledPaneControl"),
            "HideLog must leave the control pane expanded")
        assertTrue(controller.contains("return accordion.expandedPane === titledPaneControl"),
            "HideLog must read back the visible pane")
    }

    @Test
    fun `log pane places shared telemetry above a resizable log stream`() {
        val fxmlUrl = requireNotNull(MainLayoutTest::class.java.getResource("/fxml/main.fxml"))
        val fxmlPath = Path.of(fxmlUrl.toURI())
        val fxml = Files.readString(fxmlPath)
        val logPaneStart = fxml.indexOf("<TitledPane text=\"日志\"")
        assertTrue(logPaneStart >= 0)
        val logPane = fxml.substring(logPaneStart)
        val telemetryStart = logPane.indexOf("fx:id=\"logStatisticsPane\"")
        val scrollStart = logPane.indexOf("fx:id=\"logScrollPane\"")

        assertTrue(telemetryStart >= 0)
        assertTrue(scrollStart > telemetryStart)
        assertTrue(logPane.contains("VBox.vgrow=\"ALWAYS\""))
        assertTrue(logPane.contains("fitToWidth=\"true\""))
        assertTrue(logPane.contains("hbarPolicy=\"NEVER\""))
        assertTrue(logPane.contains("总对局数："))
        assertTrue(logPane.contains("实战局数（未投降）："))
        assertTrue(logPane.contains("实战胜率："))
        assertTrue(logPane.contains("fx:id=\"logTotalGameCount\""))
        assertTrue(logPane.contains("fx:id=\"logPlayedGameCount\""))
        assertTrue(logPane.contains("fx:id=\"logWinningPercentage\""))
        assertTrue(logPane.contains("fx:id=\"logGameTime\""))
        assertTrue(logPane.contains("fx:id=\"logExp\""))
        // Resolve from the classpath resource so the assertion works both
        // with hs-script-app as the Maven working directory and with the
        // reactor root used by the checked-in Beta release selector.
        val appModuleRoot = fxmlPath.parent.parent.parent.parent
        val controller = Files.readString(
            appModuleRoot.resolve("src/main/java/club/xiaojiawei/hsscript/controller/javafx/MainController.kt"),
        )
        assertTrue(controller.contains("label.isWrapText = true"), "Narrow log entries must wrap instead of clipping or scrolling horizontally")
    }
}
