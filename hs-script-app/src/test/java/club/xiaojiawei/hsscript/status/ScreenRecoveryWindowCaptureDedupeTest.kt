package club.xiaojiawei.hsscript.status

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ScreenRecoveryWindowCaptureDedupeTest {
    @Test
    fun `repeated owner keys resolve once and order and nulls are preserved`() {
        val calls = mutableMapOf<Long, Int>()
        val resolved = CaptureAuthorizationDedupe.resolveAll(listOf(10L, 10L, 20L, null, 10L, 30L)) { key ->
            calls[key] = (calls[key] ?: 0) + 1
            if (key == 20L) null else "owner-$key"
        }
        assertEquals(listOf("owner-10", "owner-10", null, null, "owner-10", "owner-30"), resolved)
        assertEquals(mapOf(10L to 1, 20L to 1, 30L to 1), calls, "each distinct key, including null results, resolves exactly once")
    }

    @Test
    fun `empty and all-null keys never resolve`() {
        var calls = 0
        assertEquals(emptyList<String?>(), CaptureAuthorizationDedupe.resolveAll(emptyList<Long?>()) { calls++; "x" })
        assertEquals(listOf(null, null), CaptureAuthorizationDedupe.resolveAll(listOf<Long?>(null, null)) { calls++; "x" })
        assertEquals(0, calls)
    }
}
