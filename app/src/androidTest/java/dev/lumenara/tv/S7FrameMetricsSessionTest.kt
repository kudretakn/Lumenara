package dev.lumenara.tv

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Synthetic delivery checks the worker lifecycle; real Window/first-frame parity needs traces. */
@RunWith(AndroidJUnit4::class)
class S7FrameMetricsSessionTest {
    @Test fun queuedFramesDrainOffMainAndFinishOnceWithoutLeakingTheWorker() {
        val reports = CopyOnWriteArrayList<String>()
        val callbackThread = AtomicReference<Thread>()
        val finished = CountDownLatch(1)
        val session = S7FrameMetricsSession(16_000_000) {
            callbackThread.set(Thread.currentThread())
            reports.add(it)
            finished.countDown()
        }
        val worker = session.handler.looper.thread
        try {
            // One queued delivery batch keeps this test short and deterministic.
            assertTrue(session.handler.post {
                session.add(1_712_000_000, true, 2)
                repeat(100) { session.add(16_000_000, false, 0) }
            })
        } finally {
            session.finish()
            session.finish()
        }
        assertTrue("Summary not delivered", finished.await(3, TimeUnit.SECONDS))
        worker.join(3_000)
        assertFalse("Foreground worker leaked after finish", worker.isAlive)
        assertSame(worker, callbackThread.get())
        assertNotSame(Looper.getMainLooper().thread, callbackThread.get())
        assertEquals(1, reports.size)
        val report = reports.single()
        assertTrue(report.contains("count=101 "))
        assertTrue(report.contains("first_draw_count=1 first_draw_max_ms=1712.0 "))
        assertTrue(report.endsWith("dropped_reports=2"))
    }

    @Test fun emptyForegroundStopsWithoutManufacturingAFrameSummary() {
        val reports = CopyOnWriteArrayList<String>()
        val session = S7FrameMetricsSession(16_000_000) { reports.add(it) }
        val worker = session.handler.looper.thread
        session.finish()
        worker.join(3_000)
        assertFalse("Empty-session worker leaked", worker.isAlive)
        assertTrue(reports.isEmpty())
    }
}
