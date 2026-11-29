package dev.lumenara.vlc

import dev.lumenara.player.api.PlaybackSession
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class VlcStopGuardTest {
    private class Player(val stop: () -> Unit)
    private class Output(val generation: Long)

    /** Fake JNI/resources, real stop guard, input barrier and session mutex. */
    private class Engine(timeoutMs: Long) {
        val guard = VlcStopGuard(timeoutMs)
        val mutex = Mutex()
        val session = PlaybackSession()
        val events = Collections.synchronizedList(mutableListOf<String>())
        var player: Player? = null
        var descriptor: Any? = null
        var output: Output? = null
        val abandoned = mutableListOf<List<Any?>>()

        fun open(layout: Output, stop: () -> Unit = {}): Player? {
            if (layout.generation != guard.outputGeneration) return null
            output = layout
            descriptor = Any()
            return (player ?: Player(stop).also { player = it }).also { events += "open" }
        }

        suspend fun stop() {
            val p = player
            guard.closeInput(
                cancelReads = { events += "cancel" },
                stopNative = { guard.awaitStop { events += "stop"; p?.stop?.invoke() } },
                clearMedia = { events += "clear" },
                closeDescriptor = { events += "close"; descriptor = null },
                abandon = {
                    events += "abandon"
                    abandoned += listOf(p, descriptor, output)
                    player = null
                    descriptor = null
                    output = null
                },
            )
        }

        suspend fun finish(release: CompletableDeferred<Unit>) = mutex.withLock {
            withContext(NonCancellable) {
                try { stop() } finally { session.releaseInput(release) }
            }
        }
    }

    @Test fun normalStopKeepsOrderPlayerOutputAndIoCleanupThread() = runBlocking {
        val engine = Engine(2_000)
        val output = Output(0)
        val caller = Thread.currentThread()
        var worker: Thread? = null
        val player = engine.open(output) { worker = Thread.currentThread() }
        val events = mutableListOf<String>()
        // Assert each normal cleanup action remains on its caller (IO in VlcEngine).
        engine.guard.closeInput(
            cancelReads = { assertSame(caller, Thread.currentThread()); events += "cancel" },
            stopNative = { engine.guard.awaitStop { worker = Thread.currentThread(); events += "stop" } },
            clearMedia = { assertSame(caller, Thread.currentThread()); events += "clear" },
            closeDescriptor = { assertSame(caller, Thread.currentThread()); events += "close" },
            abandon = { fail("Normal stop abandoned its output") },
        )
        events += "handoff"
        assertEquals(listOf("cancel", "stop", "clear", "close", "handoff"), events)
        assertNotSame(caller, worker)
        assertTrue(checkNotNull(worker).isDaemon)
        assertEquals(0L, engine.guard.outputGeneration)
        assertSame(player, engine.open(output))
        assertSame(output, engine.output)
    }

    @Test fun timeoutReleasesMutexAndHandoffRequiresFreshPlayerAndOutputAndIgnoresLateStop() = runBlocking {
        checkTimeout(lateFailure = false)
    }

    @Test fun lateNativeFailureCannotAffectReplacement() = runBlocking {
        checkTimeout(lateFailure = true)
    }

    private suspend fun checkTimeout(lateFailure: Boolean) = coroutineScope {
        val engine = Engine(150)
        val oldOutput = Output(0)
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val nativeReturned = CountDownLatch(1)
        var worker: Thread? = null
        val oldPlayer = engine.open(oldOutput) {
            worker = Thread.currentThread()
            entered.countDown()
            try {
                check(unblock.await(5, TimeUnit.SECONDS))
                if (lateFailure) error("late native failure")
            } finally { nativeReturned.countDown() }
        }
        val oldDescriptor = engine.descriptor
        val release = engine.session.holdInput()
        val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val cleanup = async(io) { engine.finish(release) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val next = async {
                engine.session.awaitInputRelease()
                engine.mutex.withLock {
                    assertNull("Queued attempts must reject an abandoned layout", engine.open(oldOutput))
                    val freshOutput = Output(engine.guard.outputGeneration)
                    engine.open(freshOutput)
                }
            }
            yield()
            assertFalse(next.isCompleted)
            // The IO executor is available while native stop remains stuck; Main is free too.
            withTimeout(2_000) { withContext(io) { assertEquals(1L, unblock.count) } }
            val replacement = withTimeout(2_000) { next.await() }
            cleanup.await()
            assertNotSame(oldPlayer, replacement)
            assertNotSame(oldOutput, engine.output)
            assertEquals(1L, engine.guard.outputGeneration)
            assertEquals(listOf("open", "cancel", "stop", "abandon", "open"), engine.events.toList())
            assertEquals(1, engine.abandoned.size)
            assertSame(oldPlayer, engine.abandoned.single()[0])
            assertSame(oldDescriptor, engine.abandoned.single()[1])
            assertSame(oldOutput, engine.abandoned.single()[2])
            val newDescriptor = engine.descriptor
            val newOutput = engine.output
            unblock.countDown()
            assertTrue(nativeReturned.await(2, TimeUnit.SECONDS))
            withContext(Dispatchers.IO) { checkNotNull(worker).join(2_000) }
            assertFalse(checkNotNull(worker).isAlive)
            assertSame(replacement, engine.player)
            assertSame(newDescriptor, engine.descriptor)
            assertSame(newOutput, engine.output)
            assertEquals(1L, engine.guard.outputGeneration)
            assertEquals(listOf("open", "cancel", "stop", "abandon", "open"), engine.events.toList())
            engine.stop()
            assertEquals(listOf("cancel", "stop", "clear", "close"), engine.events.takeLast(4))
            assertSame(replacement, engine.player)
            assertSame(newOutput, engine.output)
        } finally {
            unblock.countDown()
            io.close()
        }
    }

    @Test fun nativeExceptionRetainsExistingDescriptorCleanupAndDoesNotAdvanceOutput() = runBlocking {
        val engine = Engine(2_000)
        val player = engine.open(Output(0)) { error("native failure") }
        try {
            engine.stop()
            fail("Expected native error")
        } catch (expected: IllegalStateException) {
            assertEquals("native failure", expected.message)
        }
        assertEquals(listOf("open", "cancel", "stop", "close"), engine.events.toList())
        assertEquals(0L, engine.guard.outputGeneration)
        assertSame(player, engine.player)
        assertTrue(engine.abandoned.isEmpty())
    }
}
