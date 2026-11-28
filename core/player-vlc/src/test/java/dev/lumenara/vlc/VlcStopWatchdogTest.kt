package dev.lumenara.vlc

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class VlcStopWatchdogTest {
    @Test fun completedStopKeepsPlayerReusableAndRunsOffTheCaller() = runBlocking {
        val caller = Thread.currentThread()
        val releases = AtomicInteger()
        val result = VlcStopWatchdog.stop(2_000, {
            assertNotSame("Never run JNI on the caller/Main", caller, Thread.currentThread())
        }, { releases.incrementAndGet() })
        assertTrue(checkNotNull(result).isSuccess)
        assertEquals(0, releases.get())
    }

    @Test fun hungStopReturnsWithoutClosingFdAndLateReturnClosesThenReleasesExactlyOnce() = runBlocking {
        val nativeReturn = CountDownLatch(1)
        val released = CountDownLatch(1)
        val closes = AtomicInteger()
        val releases = AtomicInteger()
        try {
            val result = withTimeout(2_000) {
                VlcStopWatchdog.stop(50, {
                    nativeReturn.await() // Simulate uninterruptible JNI, outside the coroutine tree.
                    closes.incrementAndGet()
                }, {
                    assertEquals("fd-close follows stop and precedes release", 1, closes.get())
                    releases.incrementAndGet()
                    released.countDown()
                })
            }
            assertNull("Watchdog must leave the blocked native thread behind", result)
            assertEquals("Timeout must retain the fd", 0, closes.get())
            assertEquals("Timeout must not release an in-use player", 0, releases.get())
        } finally { nativeReturn.countDown() }
        assertTrue(released.await(2, TimeUnit.SECONDS))
        assertEquals(1, closes.get())
        assertEquals(1, releases.get())
    }

    @Test fun cancellationAlsoTransfersOwnershipToTheWorker() = runBlocking {
        val started = CountDownLatch(1)
        val nativeReturn = CountDownLatch(1)
        val released = CountDownLatch(1)
        val stop = launch(Dispatchers.Default) {
            VlcStopWatchdog.stop(2_000, { started.countDown(); nativeReturn.await() }, { released.countDown() })
        }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            withTimeout(2_000) { stop.cancelAndJoin() }
            assertEquals(1L, released.count)
        } finally { nativeReturn.countDown() }
        assertTrue(released.await(2, TimeUnit.SECONDS))
    }

    @Test fun throwingStopDoesNotReleaseUncertainNativeOwnership() = runBlocking {
        val released = AtomicInteger()
        val result = VlcStopWatchdog.stop(2_000, { error("native failure") }, { released.incrementAndGet() })
        assertTrue(checkNotNull(result).isFailure)
        assertEquals(0, released.get())
    }

    @Test fun completionRacingDeadlineHasExactlyOneOwner() = runBlocking {
        repeat(50) {
            val released = CountDownLatch(1)
            val releases = AtomicInteger()
            val result = VlcStopWatchdog.stop(1, {}, { releases.incrementAndGet(); released.countDown() })
            if (result == null) {
                assertTrue(released.await(2, TimeUnit.SECONDS))
                assertEquals(1, releases.get())
            } else {
                assertTrue(result.isSuccess)
                assertEquals(0, releases.get())
            }
        }
    }
}
