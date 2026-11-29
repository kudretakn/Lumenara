package dev.lumenara.tv

import org.junit.Assert.*
import org.junit.Test

class S10ArtworkRequestTest {
    @Test fun nullEmptyAndWhitespaceNeverConstructRequestsEvenWithKnownSize() {
        var builds = 0
        for (address in listOf(null, "", " ", "\t\n")) {
            assertNull(s10ArtworkRequestOrNull(address, 200, 100) { builds++; it })
        }
        assertEquals(0, builds)
    }

    @Test fun presentAddressWaitsForBothDimensionsAndIsPassedThroughUnchanged() {
        var builds = 0
        val address = "https://fixture.invalid/art"
        for ((width, height) in listOf(0 to 100, 200 to 0, -1 to 100)) {
            assertNull(s10ArtworkRequestOrNull(address, width, height) { builds++; it })
        }
        assertEquals(0, builds)
        assertSame(address, s10ArtworkRequestOrNull(address, 200, 100) { builds++; it })
        assertEquals(1, builds)
    }
}
