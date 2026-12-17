package club.xiaojiawei.hsscript.strategy

import club.xiaojiawei.hsscriptcardsdk.mcts.ControllerCancellationCorrelation
import club.xiaojiawei.hsscriptcardsdk.mcts.PhaseCancellationEvidence
import club.xiaojiawei.hsscriptcardsdk.mcts.PhaseCancellationOrigin
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PhaseCancellationCorrelationTest {
    @Test fun `phase cancellation correlates the actual interrupted worker dispatch`() {
        val ready = CountDownLatch(1)
        val result = AtomicReference<PhaseCancellationEvidence?>()
        val worker = Thread {
            val scope = ControllerCancellationCorrelation.open(42, 3, "dispatch")
            try {
                ready.countDown()
                CountDownLatch(1).await()
            } catch (_: InterruptedException) {
                result.set(ControllerCancellationCorrelation.matching("dispatch", 42, 3))
            } finally { scope.close() }
        }
        worker.start()
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            AbstractPhaseStrategy.addTask(worker)
            AbstractPhaseStrategy.cancelAllTask(PhaseCancellationOrigin("GAME_TURN_MAIN_END", 42, 3))
            worker.join(5000)
            val evidence = assertNotNull(result.get())
            assertEquals(worker.id, evidence.threadId)
            assertEquals("dispatch", evidence.dispatchId)
            assertEquals("GAME_TURN_MAIN_END", evidence.origin.reason)
        } finally {
            worker.interrupt()
            worker.join(5000)
        }
    }
}
