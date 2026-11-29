package dev.lumenara.vlc

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class VlcPlayerStateTest {
    private class Player(var attached: Boolean = false)

    private class Adapter {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val output = Any()
        private val main = Thread.currentThread()
        val state = VlcPlayerState<Player, Any>(
            checkMain = { assertSame("Output work must run on Main", main, Thread.currentThread()) },
            areViewsAttached = { it.attached },
            attachViews = { p, _ -> calls.add("attach"); p.attached = true },
            detachViews = { p -> calls.add("detach"); p.attached = false },
            nativePlay = { p -> assertTrue(p.attached); calls.add("play") },
        )

        fun open() = state.acquire { calls.add("create"); Player() }
        fun bind(p: Player, target: Any = output) = state.bindOutput(p, target)
        fun ready(p: Player, target: Any = output) = state.surfacesCreated(p, target)

        suspend fun stop(timeoutMs: Long = 2_000, nativeStop: () -> Unit = {}) {
            state.beginStop()
            val result = VlcStopWatchdog.stop(timeoutMs, {
                assertNotSame("Native stop must not run on Main", main, Thread.currentThread())
                calls.add("stop")
                nativeStop()
                calls.add("media-clear")
                calls.add("close")
            }, { calls.add("release") })
            state.finishStop(result?.isSuccess == true)
        }
    }

    @Test fun stopBeforeDetachNewInputReusesPlayerAndSurface() = runBlocking {
        val adapter = Adapter()
        val p = adapter.open()
        adapter.bind(p)
        adapter.ready(p)
        adapter.state.play()
        adapter.stop()
        assertEquals("Healthy live zaps retain the output generation", 0, adapter.state.outputGeneration)
        assertFalse(adapter.state.retired)
        assertSame("Healthy stops retain the native renderer", p, adapter.open())
        adapter.bind(p)
        adapter.state.play()
        assertEquals("WAITING surfaces must not start native play", 1, adapter.calls.count { it == "play" })
        adapter.ready(p)
        assertEquals(listOf("create", "attach", "play", "stop", "media-clear", "close", "detach", "attach", "play"), adapter.calls)
    }

    @Test fun newPlayerAndFocusRetryWaitForTheirOwnOutput() {
        val adapter = Adapter()
        val p = adapter.open()
        adapter.bind(p)
        adapter.state.play()
        assertFalse(adapter.calls.contains("play"))
        adapter.ready(p)
        // AWindow can detach itself after a Surface is destroyed. A focus play must rebind.
        p.attached = false
        adapter.state.surfacesDestroyed(p, adapter.output)
        adapter.state.play()
        assertEquals(1, adapter.calls.count { it == "play" })
        adapter.ready(p)
        assertEquals(listOf("create", "attach", "play", "attach", "play"), adapter.calls)
    }

    @Test fun synchronousSurfaceCreationDuringAttachPlaysOnlyOnce() {
        val p = Player()
        val output = Any()
        var plays = 0
        lateinit var state: VlcPlayerState<Player, Any>
        state = VlcPlayerState({}, { it.attached }, { player, _ ->
            player.attached = true
            state.surfacesCreated(player, output)
        }, { it.attached = false }, { plays++ })
        state.acquire { p }
        state.bindOutput(p, output)
        state.play()
        assertEquals(1, plays)
        p.attached = false
        state.surfacesDestroyed(p, output)
        state.play()
        assertEquals(2, plays)
    }

    @Test fun lateSurfaceCallbacksCannotPlayAfterPauseOrDetach(): Unit = runBlocking {
        val adapter = Adapter()
        val p = adapter.open()
        adapter.bind(p)
        adapter.state.play()
        adapter.state.pause()
        adapter.ready(p)
        assertFalse(adapter.calls.contains("play"))
        adapter.state.play()
        adapter.stop()
        adapter.ready(p)
        assertEquals(1, adapter.calls.count { it == "play" })
        // Output was cleared by stop: the next input must bind explicitly.
        assertThrows(IllegalStateException::class.java) { adapter.state.play() }
    }

    @Test fun playWithoutOutputFailsBeforeEnteringNativeCode() {
        val adapter = Adapter()
        adapter.open()
        assertThrows(IllegalStateException::class.java) { adapter.state.play() }
        assertFalse(adapter.calls.contains("play"))
    }

    @Test fun stopBeforeAnyDisplayedFrameStillReusesOutputAfterNativeStopReturns() = runBlocking {
        val adapter = Adapter()
        val p = adapter.open()
        adapter.bind(p)
        adapter.ready(p)
        adapter.state.play() // Playing/Vout are not evidence of a displayed frame.
        adapter.stop()
        assertFalse("A completed stop can retain the player", adapter.state.retired)
        assertSame(p, adapter.open())
        assertEquals(0, adapter.state.outputGeneration)
        adapter.bind(p) // Successful stop disconnected the producer even with no frames.
        adapter.state.play()
        adapter.ready(p)
        adapter.stop()
        val freshOutput = Any()
        adapter.bind(p, freshOutput)
        adapter.state.play()
        adapter.ready(p) // A late callback has the same player but the old layout.
        assertEquals(2, adapter.calls.count { it == "play" })
        adapter.ready(p, freshOutput)
        assertEquals(3, adapter.calls.count { it == "play" })
        adapter.state.surfacesDestroyed(p, adapter.output)
        adapter.state.play()
        assertEquals("Old surface destruction cannot unready the replacement", 4,
            adapter.calls.count { it == "play" })
    }

    @Test fun disposedOutputCannotReattachOnFocusGainOrAQueuedSurfaceCallback(): Unit = runBlocking {
        val adapter = Adapter()
        val p = adapter.open()
        adapter.bind(p)
        adapter.ready(p)
        adapter.state.play()
        adapter.state.suspendOutput(adapter.output)
        adapter.state.play()
        adapter.ready(p)
        assertEquals(listOf("create", "attach", "play"), adapter.calls)
        adapter.stop()
        assertEquals(0, adapter.state.outputGeneration)
        adapter.bind(p)
    }

    @Test fun queuedRetryCannotBindAnyOutputUntilNativeStopAndFdCloseComplete() = runBlocking {
        val adapter = Adapter()
        val p = adapter.open()
        adapter.bind(p)
        adapter.ready(p)
        adapter.state.play()
        val returnFromNative = CountDownLatch(1)
        val enteredNative = CompletableDeferred<Unit>()
        try {
            val stop = launch {
                adapter.stop {
                    enteredNative.complete(Unit)
                    returnFromNative.await()
                }
            }
            enteredNative.await()
            assertThrows(IllegalStateException::class.java) { adapter.bind(p) }
            assertThrows(IllegalStateException::class.java) { adapter.bind(p, Any()) }
            adapter.state.play()
            adapter.ready(p)
            assertEquals(1, adapter.calls.count { it == "play" })
            assertFalse(adapter.calls.contains("close"))
            assertTrue("Native producer retains its attached window during stop", p.attached)
            assertFalse("Never detach before native stop returns", adapter.calls.contains("detach"))
            adapter.state.suspendOutput(adapter.output)
            assertTrue("Disposal must not detach during native stop", p.attached)
            returnFromNative.countDown()
            stop.join()
            assertEquals(0, adapter.state.outputGeneration)
            assertEquals(listOf("create", "attach", "play", "stop", "media-clear", "close", "detach"), adapter.calls)
        } finally { returnFromNative.countDown() }
    }

    @Test fun retiredAdapterIsReplacedForAnAlreadyWaitingPlayback(): Unit = runBlocking {
        val created = mutableListOf<Adapter>()
        val owner = VlcAdapterOwner(create = { Adapter().also { created.add(it) } }, isRetired = { it.state.retired })
        val nativeReturn = CountDownLatch(1)
        val workerReturned = CountDownLatch(1)
        val stopping = CompletableDeferred<Unit>()
        lateinit var retired: Adapter
        lateinit var abandoned: Player
        try {
            val first = launch {
                owner.withAdapter { adapter ->
                    retired = adapter
                    abandoned = adapter.open()
                    adapter.bind(abandoned)
                    adapter.ready(abandoned)
                    adapter.state.play()
                    stopping.complete(Unit)
                    adapter.stop(50) { nativeReturn.await(); workerReturned.countDown() }
                    assertTrue(adapter.state.retired)
                    assertEquals(1, adapter.state.outputGeneration)
                    assertTrue("Watchdog cannot disconnect the old producer", abandoned.attached)
                    assertFalse("Retirement must not enter JNI on Main", adapter.calls.contains("detach"))
                    assertFalse("Timed-out worker still owns the fd", adapter.calls.contains("close"))
                }
            }
            stopping.await()
            val next = async(start = CoroutineStart.UNDISPATCHED) {
                owner.withAdapter { adapter ->
                    assertNotSame(retired, adapter)
                    assertNotSame("Never reuse a retired decoder's output", retired.output, adapter.output)
                    val p = adapter.open()
                    assertNotSame(abandoned, p)
                    adapter.bind(p)
                    adapter.state.play()
                    // Late callbacks from the retired player cannot start the replacement.
                    adapter.ready(abandoned)
                    assertFalse(adapter.calls.contains("play"))
                    adapter.ready(p)
                    assertEquals(listOf("create", "attach", "play"), adapter.calls)
                    adapter
                }
            }
            assertFalse("Replacement waits for bounded cleanup", next.isCompleted)
            first.join()
            val replacement = next.await()
            owner.withAdapter { assertSame("Healthy retry reuses its adapter", replacement, it) }
            assertEquals(2, created.size)
            assertThrows(java.io.IOException::class.java) { retired.open() }
        } finally {
            nativeReturn.countDown()
            assertTrue(workerReturned.await(2, TimeUnit.SECONDS))
        }
    }

    @Test fun throwingStopAlsoRetiresAndNextPlaybackCreatesFreshAdapter() = runBlocking {
        val owner = VlcAdapterOwner(create = { Adapter() }, isRetired = { it.state.retired })
        val old = owner.withAdapter { adapter ->
            val p = adapter.open()
            adapter.bind(p)
            adapter.stop { error("native ownership unknown") }
            assertTrue(adapter.state.retired)
            adapter
        }
        owner.withAdapter { assertNotSame(old, it) }
        assertFalse(old.calls.contains("close"))
        assertFalse(old.calls.contains("release"))
    }
}
