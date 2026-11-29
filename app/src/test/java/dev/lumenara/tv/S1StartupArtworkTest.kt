package dev.lumenara.tv

import coil.decode.DataSource
import org.junit.Assert.*
import org.junit.Test

class S1StartupArtworkTest {
    @Test fun summaryKeepsCacheOriginsFailuresPendingAndDecodeWallTimeSeparate() {
        val stats = S1ArtworkStats()
        repeat(7) { assertTrue(stats.start()) }
        DataSource.entries.forEach { stats.outcome(it) }
        stats.outcome(null)
        stats.outcome(null, cancel = true)
        stats.decodeStart()
        stats.decodeEnd(100, 342, 500)
        stats.decodeStart()
        stats.decodeEnd(20, 0, 0, produced = false) // A decoder can decline this source.
        stats.decodeStart() // A decode still running at the endpoint is not reported as completed.
        val summary = checkNotNull(stats.finish())
        for (field in listOf("started=7", "memory_cache=1", "memory=1", "disk=1", "network=1",
            "error=1", "cancelled=1", "pending=1", "decode_started=3", "decode_ended=2", "decoded=1", "decode_wall_ns=120",
            "max_width_px=342", "max_height_px=500")) assertTrue(field, summary.split(' ').contains(field))
        assertFalse(stats.start())
        stats.outcome(DataSource.NETWORK)
        stats.decodeEnd(200, 1000, 1000)
        assertNull(stats.finish())
    }
}
