package club.xiaojiawei.hsscript.strategy.mode

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeckSelectionInputPermitTest {
    @AfterTest
    fun reset() {
        DeckSelectionInputPermit.resetForTest()
    }

    @Test
    fun `permit is exact client bound and one use`() {
        assertTrue(
            DeckSelectionInputPermit.issue(
                strategyId = "elemental-mage",
                deckSlot = 3,
                pid = 16560,
                hwnd = "native@0x190067c",
                exactWindowVerified = true,
                now = 10_000L,
            ),
        )
        assertTrue(DeckSelectionInputPermit.isValid("elemental-mage", 3, 16560, "native@0x190067c", 10_001L))
        assertFalse(DeckSelectionInputPermit.isValid("elemental-mage", 3, 16561, "native@0x190067c", 10_001L))
        assertTrue(DeckSelectionInputPermit.consume("elemental-mage", 3, 16560, "native@0x190067c", 10_002L))
        assertFalse(DeckSelectionInputPermit.consume("elemental-mage", 3, 16560, "native@0x190067c", 10_003L))
    }

    @Test
    fun `unverified or expired identity cannot authorize queue`() {
        assertFalse(
            DeckSelectionInputPermit.issue(
                strategyId = "elemental-mage",
                deckSlot = 3,
                pid = 16560,
                hwnd = "native@0x190067c",
                exactWindowVerified = false,
                now = 20_000L,
            ),
        )
        assertTrue(
            DeckSelectionInputPermit.issue(
                strategyId = "elemental-mage",
                deckSlot = 3,
                pid = 16560,
                hwnd = "native@0x190067c",
                exactWindowVerified = true,
                now = 20_000L,
            ),
        )
        assertFalse(
            DeckSelectionInputPermit.isValid(
                "elemental-mage", 3, 16560, "native@0x190067c",
                20_000L + DeckSelectionInputPermit.MAX_AGE_MS + 1,
            ),
        )
    }

    @Test
    fun `replacement or cleanup invalidation prevents stale direct start`() {
        assertTrue(
            DeckSelectionInputPermit.issue(
                strategyId = "elemental-mage",
                deckSlot = 3,
                pid = 16560,
                hwnd = "native@0x190067c",
                exactWindowVerified = true,
                now = 30_000L,
            ),
        )
        DeckSelectionInputPermit.invalidate()
        assertFalse(
            DeckSelectionInputPermit.consume(
                "elemental-mage", 3, 16560, "native@0x190067c", 30_001L,
            ),
        )

        assertTrue(
            DeckSelectionInputPermit.issue(
                strategyId = "elemental-mage",
                deckSlot = 3,
                pid = 16560,
                hwnd = "native@0x190067c",
                exactWindowVerified = true,
                now = 31_000L,
            ),
        )
        DeckSelectionInputPermit.invalidate()
        assertFalse(
            DeckSelectionInputPermit.consume(
                "elemental-mage", 3, 16560, "native@0x190067c", 31_001L,
            ),
        )
    }
}
