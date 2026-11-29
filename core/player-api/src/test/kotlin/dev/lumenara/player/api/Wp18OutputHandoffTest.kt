package dev.lumenara.player.api

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Wp18OutputHandoffTest {
    @Test fun bothDirectionsWaitForNativeStopAndDetachBeforeIncomingAttach() = runTest {
        for (outgoing in EngineKind.entries) {
            val incoming = EngineKind.entries.single { it != outgoing }
            val gate = OutputHandoff()
            val nativeStopped = CompletableDeferred<Unit>()
            val detached = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()
            val owner = Any()
            val cleanup = backgroundScope.async(start = CoroutineStart.LAZY) {
                order += "stop requested"
                nativeStopped.await()
                order += "native stop returned"
                // VLC: clear media and fd-close, then detach; Media3: stop + clear ack.
                detached.await()
                order += "output detached"
                true
            }
            gate.register(owner, outgoing) { cleanup.also { it.start() } }
            val next = async {
                assertTrue(gate.handoffTo(incoming))
                order += "incoming attached"
            }
            runCurrent()
            assertEquals(listOf("stop requested"), order)
            nativeStopped.complete(Unit)
            runCurrent()
            assertFalse(next.isCompleted)
            detached.complete(Unit)
            next.await()
            assertEquals(listOf("stop requested", "native stop returned", "output detached", "incoming attached"), order)
            assertEquals(0L, gate.generation)
        }
    }

    @Test fun timeoutUsesNewOutputAndLateCleanupCannotReleaseReplacementInEitherDirection() = runTest {
        for (outgoing in EngineKind.entries) {
            val incoming = EngineKind.entries.single { it != outgoing }
            val gate = OutputHandoff(100)
            val oldOwner = Any()
            val native = CompletableDeferred<Boolean>()
            gate.register(oldOwner, outgoing) { native }
            val next = async { gate.handoffTo(incoming) }
            runCurrent()
            advanceTimeBy(100)
            assertFalse(next.await())
            assertEquals(1L, gate.generation)
            assertFalse(native.isCancelled)
            val replacement = CompletableDeferred<Boolean>()
            gate.register(Any(), incoming) { replacement }
            native.complete(true)
            gate.released(oldOwner)
            val returnTrip = async { gate.handoffTo(outgoing) }
            runCurrent()
            assertFalse(returnTrip.isCompleted)
            replacement.complete(true)
            assertTrue(returnTrip.await())
        }
    }

    @Test fun sameEngineZapsDoNotRetireOrChangeOutput() = runTest {
        val gate = OutputHandoff()
        val owner = Any()
        gate.register(owner, EngineKind.VLC) { error("Zap must retain output") }
        repeat(5) { assertTrue(gate.handoffTo(EngineKind.VLC, owner)) }
        assertEquals(0L, gate.generation)
    }

    @Test fun nativeWatchdogAbandonmentAlsoAdvancesOutput() = runTest {
        val gate = OutputHandoff()
        gate.register(Any(), EngineKind.VLC) { CompletableDeferred(false) }
        assertFalse(gate.handoffTo(EngineKind.MEDIA3))
        assertEquals(1L, gate.generation)
    }

    @Test fun cancellingWaiterDoesNotCancelNativeCleanupOrAdmitAnotherOwner() = runTest {
        val gate = OutputHandoff()
        val native = CompletableDeferred<Boolean>()
        gate.register(Any(), EngineKind.VLC) { native }
        val waiter = launch { gate.handoffTo(EngineKind.MEDIA3) }
        runCurrent()
        waiter.cancelAndJoin()
        assertFalse(native.isCancelled)
        val next = async { gate.handoffTo(EngineKind.MEDIA3) }
        runCurrent()
        assertFalse(next.isCompleted)
        native.complete(true)
        assertTrue(next.await())
    }

    @Test fun timedOutInputIsIsolatedFromLateDescriptorCleanup() = runTest {
        val session = PlaybackSession()
        val oldInput = session.holdInput()
        session.output.register(Any(), EngineKind.VLC) { CompletableDeferred(false) }
        session.handoffTo(EngineKind.MEDIA3)
        val freshInput = session.holdInput()
        session.releaseInput(oldInput)
        val waiter = async { session.awaitInputRelease() }
        runCurrent()
        assertFalse(waiter.isCompleted)
        session.releaseInput(freshInput)
        waiter.await()
    }
}
