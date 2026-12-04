package club.xiaojiawei.hsscript.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MainWindowPlacementPolicyTest {
    private val primary = MainWindowPlacementPolicy.ScreenBounds(0.0, 0.0, 1920.0, 1080.0, primary = true)

    @Test
    fun `first user drag on fresh install persists manual placement`() {
        val savedX = 1400.0
        val savedY = 80.0
        val persistedUserPositioned = MainWindowPlacementPolicy.userPositionedAfterMove(isMainWindow = true)

        assertTrue(persistedUserPositioned)
        assertEquals(
            MainWindowPlacementPolicy.Position(1400.0, 80.0),
            MainWindowPlacementPolicy.resolve(
                screens = listOf(primary),
                savedX = savedX,
                savedY = savedY,
                windowWidth = 300.0,
                windowHeight = 590.0,
                rightMargin = 12.0,
                userPositioned = persistedUserPositioned,
            ),
        )
    }

    @Test
    fun `legacy saved main location migrates to right edge default`() {
        val position = MainWindowPlacementPolicy.resolve(
            screens = listOf(primary),
            savedX = 1513.0,
            savedY = 77.0,
            windowWidth = 300.0,
            windowHeight = 590.0,
            rightMargin = 12.0,
            userPositioned = false,
        )

        assertEquals(MainWindowPlacementPolicy.Position(1608.0, 77.0), position)
    }

    @Test
    fun `user placement on secondary monitor is preserved and clamped there`() {
        val secondary = MainWindowPlacementPolicy.ScreenBounds(-1920.0, 0.0, 0.0, 1080.0)
        val position = MainWindowPlacementPolicy.resolve(
            screens = listOf(primary, secondary),
            savedX = -1900.0,
            savedY = 200.0,
            windowWidth = 300.0,
            windowHeight = 590.0,
            rightMargin = 12.0,
            userPositioned = true,
        )

        assertEquals(MainWindowPlacementPolicy.Position(-1900.0, 200.0), position)
    }

    @Test
    fun `offscreen saved user location clamps to primary work area`() {
        val position = MainWindowPlacementPolicy.resolve(
            screens = listOf(primary),
            savedX = 5000.0,
            savedY = -900.0,
            windowWidth = 300.0,
            windowHeight = 590.0,
            rightMargin = 12.0,
            userPositioned = true,
        )

        assertEquals(MainWindowPlacementPolicy.Position(1608.0, 0.0), position)
    }
}
