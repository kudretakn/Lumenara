package dev.lumenara.data

import dev.lumenara.player.api.SetupPlaybackGate
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SetupPlaybackGateTest {
    @Test fun probeWaitsForStreamCleanupAndRejectsNewPlaybackUntilLeavingSetup() = runBlocking {
        val gate = SetupPlaybackGate()
        val started = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val allowClose = CompletableDeferred<Unit>()
        var closed = false
        val stream = launch {
            gate.playback {
                try { started.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { cleaning.complete(Unit); allowClose.await(); closed = true } }
            }
        }
        started.await()
        gate.enterSetup()
        val probe = async { gate.stopAndAwait(); assertTrue(closed) }
        cleaning.await()
        assertFalse(probe.isCompleted)
        var openedAnotherStream = false
        launch { gate.playback { openedAnotherStream = true } }.join()
        assertFalse(openedAnotherStream)
        allowClose.complete(Unit)
        probe.await(); stream.join()
        gate.leaveSetup()
        gate.playback { openedAnotherStream = true }
        assertTrue(openedAnotherStream)
    }
}
