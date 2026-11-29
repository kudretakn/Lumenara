package dev.lumenara.design

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test

class S4FontLoadTest {
    @Test fun undispatchedCallerStillConstructsTheFontOnTheWorker() = runBlocking {
        val caller = Thread.currentThread()
        val token = Any()
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val font = S4FontLoad<Any>(worker, Mutex())
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                font.get {
                    assertNotSame("Actual construction must leave the caller thread", caller, Thread.currentThread())
                    token
                }
            }
            assertSame(token, result.await())
        }
    }

    @Test fun racingPreloadAndResolversConstructEachFaceOnceAndSerializeFaces() = runBlocking {
        Executors.newFixedThreadPool(4).asCoroutineDispatcher().use { worker ->
            val gate = Mutex()
            val first = S4FontLoad<Any>(worker, gate)
            val second = S4FontLoad<Any>(worker, gate)
            val firstToken = Any()
            val secondToken = Any()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val firstReads = AtomicInteger()
            val secondReads = AtomicInteger()
            val active = AtomicInteger()
            val maximum = AtomicInteger()
            val firstResult = async(start = CoroutineStart.UNDISPATCHED) {
                first.get {
                    firstReads.incrementAndGet()
                    maximum.accumulateAndGet(active.incrementAndGet()) { previous, current -> maxOf(previous, current) }
                    entered.countDown()
                    try {
                        check(release.await(5, TimeUnit.SECONDS)) { "Test did not release the font read" }
                        firstToken
                    } finally { active.decrementAndGet() }
                }
            }
            val contenders = try {
                assertTrue("Worker must enter construction", entered.await(5, TimeUnit.SECONDS))
                List(40) { index ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        if (index % 2 == 0) first.get {
                            firstReads.incrementAndGet()
                            error("Concurrent requests must share the first read")
                        } else second.get {
                            secondReads.incrementAndGet()
                            maximum.accumulateAndGet(active.incrementAndGet()) { previous, current -> maxOf(previous, current) }
                            try { secondToken } finally { active.decrementAndGet() }
                        }
                    }
                }
            } finally { release.countDown() }
            assertSame(firstToken, firstResult.await())
            contenders.awaitAll().forEachIndexed { index, result ->
                assertSame(if (index % 2 == 0) firstToken else secondToken, result)
            }
            assertEquals(1, firstReads.get())
            assertEquals(1, secondReads.get())
            assertEquals("Only one raw construction may run at a time", 1, maximum.get())
        }
    }

    @Test fun failedConstructionReleasesTheGateAndDoesNotCacheAValue() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val font = S4FontLoad<Any>(worker, Mutex())
            val failure = IllegalStateException("fixture")
            try {
                font.get { throw failure }
                fail("Expected construction failure")
            } catch (actual: IllegalStateException) { assertEquals(failure.message, actual.message) } // coroutines may rethrow a copy
            val token = Any()
            assertSame(token, font.get { token })
            assertSame(token, font.get { error("A successful read must be cached") })
        }
    }
}
