package club.xiaojiawei.hsscript.statistics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class GameExecutionTelemetryTest {
    @Test
    fun `mulligan to terminal timestamps measure a completed win`() {
        val mulliganStart = 1_800_000_000_000L
        val terminalWin = mulliganStart + 12 * 60_000L + 30_000L

        val duration = GameExecutionTelemetry.executionDurationSeconds(mulliganStart, terminalWin)

        assertEquals(750L, duration)
        assertEquals(48.0, GameExecutionTelemetry.experiencePerMinute(600, duration))
        assertEquals(12, GameExecutionTelemetry.displayDurationMinutes(duration))
    }

    @Test
    fun `mulligan to terminal timestamps measure a completed loss the same way`() {
        val mulliganStart = 1_800_000_000_000L
        val terminalLoss = mulliganStart + 7 * 60_000L + 15_000L

        val duration = GameExecutionTelemetry.executionDurationSeconds(mulliganStart, terminalLoss)

        assertEquals(435L, duration)
        assertEquals(600.0 / 7.25, GameExecutionTelemetry.experiencePerMinute(600, duration))
        assertEquals(7, GameExecutionTelemetry.displayDurationMinutes(duration))
    }

    @Test
    fun `missing zero and reversed boundaries do not fabricate a rate`() {
        assertNull(GameExecutionTelemetry.executionDurationSeconds(0L, 1_000L))
        assertNull(GameExecutionTelemetry.executionDurationSeconds(1_000L, 0L))
        assertNull(GameExecutionTelemetry.executionDurationSeconds(2_000L, 1_000L))
        assertNull(GameExecutionTelemetry.experiencePerMinute(600, 0L))
        assertNull(GameExecutionTelemetry.experiencePerMinute(600, null))
        assertEquals(0, GameExecutionTelemetry.displayDurationMinutes(null))
    }

    @Test
    fun `sub-minute timing uses seconds for rate and floors only the display minute`() {
        val start = java.time.LocalDateTime.of(2026, 11, 28, 10, 0, 0)
        val end = start.plusSeconds(59)

        val duration = GameExecutionTelemetry.executionDurationSeconds(start, end)

        assertEquals(59L, duration)
        assertEquals(60.0, GameExecutionTelemetry.experiencePerMinute(59, duration))
        assertEquals(0, GameExecutionTelemetry.displayDurationMinutes(duration))
    }
}
