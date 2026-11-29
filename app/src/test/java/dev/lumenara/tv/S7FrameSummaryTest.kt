package dev.lumenara.tv

import org.junit.Assert.*
import org.junit.Test

class S7FrameSummaryTest {
    @Test fun retainsFirstHeavyFrameThresholdsPercentilesAndDroppedReports() {
        val summary = S7FrameSummary(16_000_000)
        summary.add(1_712_000_000, true, 2)
        summary.add(16_000_000, false, 0)
        summary.add(32_000_000, false, 0)
        summary.add(50_000_000, false, 0)
        summary.add(50_000_001, false, 3)
        assertEquals(
            "ui_frames count=5 avg_ms=372.0 max_ms=1712.0 over_budget_pct=80.0 " +
                "p50_upper_ms=50 p95_upper_ms=1712 percentile_cap_ms=10000 " +
                "over_32ms=3 over_50ms=2 first_draw_count=1 first_draw_max_ms=1712.0 " +
                "budget_ms=16.0 dropped_reports=5",
            summary.report(),
        )
    }

    @Test fun invalidDurationsStayExcludedButTheirDroppedReportsRemainVisible() {
        val summary = S7FrameSummary(16_000_000)
        assertNull(summary.report())
        summary.add(0, true, 2)
        summary.add(-1, true, 3)
        assertNull(summary.report())
        summary.add(1_000_001, false, 0)
        val report = requireNotNull(summary.report())
        assertTrue(report.contains("count=1 "))
        assertTrue(report.contains("p50_upper_ms=2 p95_upper_ms=2 "))
        assertTrue(report.contains("first_draw_count=0 first_draw_max_ms=0.0 "))
        assertTrue(report.endsWith("dropped_reports=5"))
    }

    @Test fun overflowRetainsUncappedMaximumAndMultipleFirstDrawFrames() {
        val summary = S7FrameSummary(16_000_000)
        summary.add(11_000_000_000, true, 0)
        summary.add(1_712_000_000, true, 0)
        val report = requireNotNull(summary.report())
        assertTrue(report.contains("max_ms=11000.0 "))
        assertTrue(report.contains("p50_upper_ms=1712 p95_upper_ms=10000 "))
        assertTrue(report.contains("first_draw_count=2 first_draw_max_ms=11000.0 "))
    }
}
