package dev.lumenara.tv

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/** Same release summary and histogram as WP05; all access stays on the metrics looper. */
internal class S7FrameSummary(private val budgetNs: Long) {
    private val stats = Wp05FrameStats(budgetNs)
    private var droppedReports = 0L

    fun add(durationNs: Long, firstDraw: Boolean, dropped: Int) {
        droppedReports += dropped
        stats.add(durationNs, firstDraw)
    }

    fun report(): String? = if (stats.count == 0L) null else
        "ui_frames count=${stats.count} avg_ms=${stats.totalNs / stats.count / 1_000_000.0} " +
            "max_ms=${stats.maxNs / 1_000_000.0} over_budget_pct=${100.0 * stats.overBudget / stats.count} " +
            "p50_upper_ms=${stats.percentileUpperMs(50)} p95_upper_ms=${stats.percentileUpperMs(95)} " +
            "percentile_cap_ms=10000 over_32ms=${stats.over32} over_50ms=${stats.over50} " +
            "first_draw_count=${stats.firstDrawCount} first_draw_max_ms=${stats.firstDrawMaxNs / 1_000_000.0} " +
            "budget_ms=${budgetNs / 1_000_000.0} dropped_reports=$droppedReports"
}

/** One worker per foreground observation. No polling, timers, per-frame posts or retained Window. */
internal class S7FrameMetricsSession(budgetNs: Long, private val emit: (String) -> Unit) {
    private val thread = HandlerThread("S7FrameMetrics").apply { start() }
    val handler = Handler(thread.looper)
    private val summary = S7FrameSummary(budgetNs)
    private val stopping = AtomicBoolean(false)

    // Window delivers directly to handler: never retain or forward its mutable FrameMetrics object.
    fun add(durationNs: Long, firstDraw: Boolean, dropped: Int) {
        check(Looper.myLooper() === handler.looper)
        summary.add(durationNs, firstDraw, dropped)
    }

    /** Caller removes the Window listener first. Already queued callbacks precede this report. */
    fun finish() {
        if (!stopping.compareAndSet(false, true)) return
        handler.post {
            try { summary.report()?.let(emit) }
            finally { thread.quitSafely() }
        }
    }
}
