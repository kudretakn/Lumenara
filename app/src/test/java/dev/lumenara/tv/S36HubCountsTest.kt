package dev.lumenara.tv

import org.junit.Assert.*
import org.junit.Test

class S36HubCountsTest {
    @Test fun captionsKeepTurkishGroupingMissingKindsAndEmptySemantics() {
        val counts = S36HubCounts.from(mapOf("LIVE" to 39719, "SERIES" to 12))
        assertEquals("39.719 kanal", counts.caption(0))
        assertEquals("0 film", counts.caption(1))
        assertEquals("12 dizi", counts.caption(2))
        assertEquals("", counts.caption(3))
        assertFalse(counts.empty)
        assertTrue(S36HubCounts.from(emptyMap()).empty)
    }
}
