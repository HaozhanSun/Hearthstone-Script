package club.xiaojiawei.hsscript.status

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ResultCapturePhaseTraceTest {
    @Test
    fun `probe correlates measured phases and marks unobserved phases unavailable`() {
        val (value, trace) = ResultCapturePhaseTrace.probe(42L) {
            ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.SCREEN_CAPTURE) { 7 }
        }
        assertEquals(7, value)
        assertEquals(42L, trace.probeId)
        assertTrue(trace.nanos.getValue(ResultCapturePhaseTrace.Phase.SCREEN_CAPTURE) >= 0L)
        assertTrue(trace.format().contains("screenCaptureMs="))
        assertTrue(trace.format().contains("captureLockWaitMs=NA"))
        val line = ResultScreenProbeTelemetry.format(
            42L, 0L, ResultProbeCaptureTimings(phases = trace), ResultProbeOcrTimings(),
            0L, 0L, null, false, null, true, false,
        )
        assertTrue(line.contains("probeId=42"))
        assertTrue(line.contains("capturePhases=["))
        assertTrue(line.contains("screenCaptureMs="))
    }

    @Test
    fun `nested and failed probes restore outer trace`() {
        val (_, outer) = ResultCapturePhaseTrace.probe(1L) {
            assertThrows(IllegalStateException::class.java) {
                ResultCapturePhaseTrace.probe(2L) {
                    ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.SAVE) { error("failed") }
                }
            }
            ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.LOCK_WAIT) { Unit }
        }
        assertTrue(outer.nanos.containsKey(ResultCapturePhaseTrace.Phase.LOCK_WAIT))
        assertFalse(outer.nanos.containsKey(ResultCapturePhaseTrace.Phase.SAVE))
        assertEquals(0L, ResultCapturePhaseTrace.start())
    }

    @Test
    fun `authorization phase is reported and accumulates across segments`() {
        val (_, trace) = ResultCapturePhaseTrace.probe(4L) {
            ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.AUTHORIZATION) { Unit }
            ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.AUTHORIZATION) { Unit }
        }
        assertTrue(trace.nanos.containsKey(ResultCapturePhaseTrace.Phase.AUTHORIZATION))
        assertTrue(trace.format().contains("captureAuthorizationMs="))
        val (_, unmeasured) = ResultCapturePhaseTrace.probe(5L) { Unit }
        assertTrue(unmeasured.format().contains("captureAuthorizationMs=NA"))
    }

    @Test
    fun `repeated phases accumulate within one probe only`() {
        val (_, trace) = ResultCapturePhaseTrace.probe(3L) {
            repeat(2) { ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.SAVE) { Unit } }
        }
        assertEquals(setOf(ResultCapturePhaseTrace.Phase.SAVE), trace.nanos.keys)
        assertTrue(trace.nanos.getValue(ResultCapturePhaseTrace.Phase.SAVE) >= 0L)
    }
}
