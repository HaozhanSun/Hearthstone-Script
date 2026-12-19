package club.xiaojiawei.hsscript.utils

/** Pure geometry policy for placing the main window without requiring JavaFX startup in tests. */
internal object MainWindowPlacementPolicy {
    fun userPositionedAfterMove(isMainWindow: Boolean): Boolean = isMainWindow

    internal data class ScreenBounds(
        val left: Double,
        val top: Double,
        val right: Double,
        val bottom: Double,
        val primary: Boolean = false,
    )

    internal data class Position(val x: Double, val y: Double)

    fun resolve(
        screens: List<ScreenBounds>,
        savedX: Double,
        savedY: Double,
        windowWidth: Double,
        windowHeight: Double,
        rightMargin: Double,
        userPositioned: Boolean,
    ): Position {
        val primary = screens.firstOrNull { it.primary } ?: screens.firstOrNull()
            ?: return Position(savedX, savedY)
        val screen = if (userPositioned) {
            screens.maxByOrNull { intersectionArea(it, savedX, savedY, windowWidth, windowHeight) }
                ?.takeIf { intersectionArea(it, savedX, savedY, windowWidth, windowHeight) > 0.0 }
                ?: primary
        } else {
            primary
        }
        val maxX = (screen.right - windowWidth - rightMargin).coerceAtLeast(screen.left)
        val maxY = (screen.bottom - windowHeight).coerceAtLeast(screen.top)
        val x = if (userPositioned) savedX.coerceIn(screen.left, maxX) else maxX
        val y = savedY.coerceIn(screen.top, maxY)
        return Position(x, y)
    }

    private fun intersectionArea(
        screen: ScreenBounds,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
    ): Double {
        val overlapWidth = (minOf(screen.right, x + width) - maxOf(screen.left, x)).coerceAtLeast(0.0)
        val overlapHeight = (minOf(screen.bottom, y + height) - maxOf(screen.top, y)).coerceAtLeast(0.0)
        return overlapWidth * overlapHeight
    }
}
