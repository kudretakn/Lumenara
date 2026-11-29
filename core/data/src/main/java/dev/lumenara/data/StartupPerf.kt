package dev.lumenara.data

import android.os.SystemClock
import android.os.Process
import android.os.Trace
import java.util.concurrent.atomic.AtomicLong
import android.util.Log
import kotlinx.coroutines.flow.Flow

/** Call sites use fixed phase names only, never titles, IDs, credentials or addresses. */
internal object StartupPerf {
    private val spans = AtomicLong()
    fun event(event: String, fields: String = "") {
        val uptime = SystemClock.uptimeMillis()
        Trace.beginSection(event)
        try {
            Log.i("LumenaraPerf", "$event process_ms=${uptime - Process.getStartUptimeMillis()} " +
                "uptime_ms=$uptime mono_ns=${System.nanoTime()} tid=${Process.myTid()} $fields")
        } finally { Trace.endSection() }
    }
    fun searchBackfill(message: String) {
        Log.i("LumenaraPerf", message)
    }
    fun completed(event: String, millis: Long, total: Long) {
        Log.i("LumenaraPerf", "$event ms=$millis total=$total")
    }
    fun duration(event: String, millis: Long) {
        Log.i("LumenaraPerf", "$event ms=$millis")
    }
    fun elapsed(event: String, start: Long) {
        StartupPerf.event(event, "ms=${SystemClock.elapsedRealtime() - start}")
    }

    // Start/end records may be on different threads across suspension. Never keep a thread-local
    // Trace.beginSection open across a Room suspend call (Android 9 has no public async sections).
    class Span(val token: Long, val start: Long)
    fun startSpan(event: String): Span = Span(spans.incrementAndGet(), SystemClock.elapsedRealtime()).also {
        StartupPerf.event(event, "span=${it.token} edge=start")
    }
    fun endSpan(event: String, span: Span, completed: Boolean) {
        StartupPerf.event(event, "span=${span.token} edge=end ms=${SystemClock.elapsedRealtime() - span.start} " +
            "status=${if (completed) "complete" else "failed"}")
    }
    inline fun <T> measure(event: String, block: () -> T): T {
        val span = startSpan(event)
        var completed = false
        return try { block().also { completed = true } } finally {
            endSpan(event, span, completed)
        }
    }

    fun <T> measureSync(event: String, block: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        Trace.beginSection(event)
        var completed = false
        return try { block().also { completed = true } } finally {
            Trace.endSection()
            StartupPerf.event(event, "ms=${SystemClock.elapsedRealtime() - start} " +
                "status=${if (completed) "complete" else "failed"}")
        }
    }
}

/** Measures subscription through the first real result, including Room's query queue. */
internal fun <T> Flow<T>.traceFirstResult(event: String): Flow<T> = s1TraceFirstResult {
    val start = SystemClock.elapsedRealtime()
    StartupPerf.event(event, "edge=subscribe")
    val completed: () -> Unit = { StartupPerf.elapsed(event, start) }
    completed
}
