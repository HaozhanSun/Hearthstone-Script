package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.War
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MctsDiagnosticIsolationTest {
    @Test fun `concurrent producer cannot interrupt diagnostic consumer caller`() {
        val cards = arrayListOf(1, 2)
        val iterating = CountDownLatch(1)
        val modified = CountDownLatch(1)
        val producer = thread {
            check(iterating.await(5, TimeUnit.SECONDS))
            cards.add(3)
            modified.countDown()
        }
        val result = MctsLethalTelemetry.diagnosticOrNull {
            val iterator = cards.iterator()
            iterator.next()
            iterating.countDown()
            check(modified.await(5, TimeUnit.SECONDS))
            iterator.next()
        }
        producer.join(5000)
        assertNull(result)
        // The same production diagnostic entry point also tolerates incomplete state.
        MctsLethalTelemetry.recordSafely(War(false), "test", 1, null)
        assertTrue(!producer.isAlive)
        assertEquals(3, cards.size)
    }

    @Test fun `snapshot stays stable after producer changes live collection`() {
        val live = arrayListOf(1, 2)
        val snapshot = MctsLethalTelemetry.diagnosticSnapshot(live)
        live.clear()
        assertEquals(listOf(1, 2), snapshot)
    }
}
