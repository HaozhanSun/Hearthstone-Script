package club.xiaojiawei.hsscript.controller.javafx

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory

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
        val controlPane = fxml.substring(controlStart, logStart)
        assertDailyStatisticsLabels(controlPane)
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
        assertDailyStatisticsLabels(logPane)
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

    @Test
    fun `daily statistics cells fit and wrap within the minimum application width`() {
        val fxmlUrl = requireNotNull(MainLayoutTest::class.java.getResource("/fxml/main.fxml"))
        val fxmlPath = Path.of(fxmlUrl.toURI())
        val documentFactory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val document = documentFactory.newDocumentBuilder().parse(fxmlPath.toFile())
        val root = document.documentElement
        assertEquals("280.0", root.getAttribute("minWidth"), "FXML width is the app's narrow-window floor")

        val appModuleRoot = fxmlPath.parent.parent.parent.parent
        val windowUtil = Files.readString(
            appModuleRoot.resolve("src/main/java/club/xiaojiawei/hsscript/utils/WindowUtil.kt"),
        )
        assertTrue(windowUtil.contains("private const val MAIN_MIN_WIDTH = 280.0"))
        assertTrue(windowUtil.contains("stage.minWidth = MAIN_MIN_WIDTH"))

        val grids = (0 until document.getElementsByTagName("GridPane").length)
            .map { document.getElementsByTagName("GridPane").item(it) as org.w3c.dom.Element }
        val logGrid = grids.single { it.getAttribute("fx:id") == "logStatisticsPane" }
        val controlGrid = grids.single { it.getAttribute("fx:id").isEmpty() && statCells(it).size == 6 }
        assertStatGridCells(controlGrid, listOf(
            "今日总局数", "今日实战（未投降）", "今日胜率", "今日时长", "今日经验", "今日经验/分钟",
        ))
        assertStatGridCells(logGrid, listOf(
            "今日总局数", "今日实战（未投降）", "今日胜率", "今日时长", "今日经验", "今日经验/分钟",
        ))
    }

    private fun assertStatGridCells(grid: org.w3c.dom.Element, labels: List<String>) {
        val cells = statCells(grid)
        assertEquals(6, cells.size, "both panes must retain all six daily metrics")
        assertEquals(
            setOf("0:0", "0:1", "1:0", "1:1", "2:0", "2:1"),
            cells.map { "${it.getAttribute("GridPane.rowIndex")}:${it.getAttribute("GridPane.columnIndex")}" }.toSet(),
            "daily metrics must use the three-row, two-column narrow layout",
        )
        assertEquals(setOf(46.0), rowHeights(grid), "each row must fit a wrapped label plus its value")
        assertEquals(labels.toSet(), cells.map { firstChild(it, "Label").getAttribute("text") }.toSet())
        for (cell in cells) {
            assertEquals("0", cell.getAttribute("minWidth"), "cells must yield width to the window")
            assertEquals("Infinity", cell.getAttribute("maxWidth"), "cells must fill their assigned column")
            val label = firstChild(cell, "Label")
            assertEquals("true", label.getAttribute("wrapText"))
            assertEquals("TOP", label.getAttribute("contentDisplay"))
            assertEquals("0", label.getAttribute("minWidth"))
            assertEquals("Infinity", label.getAttribute("maxWidth"))
            assertTrue(descendants(label, "Text").any { it.getAttribute("fx:id").isNotBlank() },
                "each FXML label must retain its value node")
        }
    }

    private fun statCells(grid: org.w3c.dom.Element): List<org.w3c.dom.Element> =
        childElements(grid).filter {
            it.tagName == "VBox" && it.hasAttribute("GridPane.rowIndex") && it.hasAttribute("GridPane.columnIndex")
        }

    private fun rowHeights(grid: org.w3c.dom.Element): Set<Double> {
        val constraints = descendants(grid, "RowConstraints")
        val definedHeight = descendants(grid, "Double")
            .singleOrNull { it.getAttribute("fx:id") == "dataRowHeight" }
            ?.getAttribute("fx:value")
            ?.toDouble()
        return constraints.map { row ->
            val value = row.getAttribute("prefHeight")
            if (value.startsWith("\${")) requireNotNull(definedHeight) else value.toDouble()
        }.toSet()
    }

    private fun firstChild(parent: org.w3c.dom.Element, tagName: String): org.w3c.dom.Element =
        childElements(parent).single { it.tagName == tagName }

    private fun childElements(parent: org.w3c.dom.Element): List<org.w3c.dom.Element> =
        (0 until parent.childNodes.length).mapNotNull { parent.childNodes.item(it) as? org.w3c.dom.Element }

    private fun descendants(parent: org.w3c.dom.Element, tagName: String): List<org.w3c.dom.Element> =
        (0 until parent.getElementsByTagName(tagName).length)
            .map { parent.getElementsByTagName(tagName).item(it) as org.w3c.dom.Element }

    private fun assertDailyStatisticsLabels(pane: String) {
        assertTrue(pane.contains("今日总局数"))
        assertTrue(pane.contains("今日实战（未投降）"))
        assertTrue(pane.contains("今日胜率"))
        assertTrue(pane.contains("今日时长"))
        assertTrue(pane.contains("今日经验"))
        assertTrue(pane.contains("今日经验/分钟"))
    }
}
