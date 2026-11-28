package dev.lumenara.vlc

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** JNI cannot be interrupted. Only this daemon may touch the retired player/input pair. */
internal object VlcStopWatchdog {
    // A throwing stop has unknown native ownership. Prevent finalizers from releasing its fd/player.
    private val failedStops = mutableListOf<() -> Unit>()

    suspend fun stop(
        timeoutMs: Long,
        stopAndClose: () -> Unit,
        releaseAbandoned: () -> Unit,
    ): Result<Unit>? {
        val finished = CompletableDeferred<Result<Unit>>() // Deliberately not a child Job.
        val disposition = CountDownLatch(1)
        val abandoned = AtomicBoolean(true)
        thread(name = "lumenara-vlc-stop", isDaemon = true) {
            val result = runCatching(stopAndClose)
            if (result.isFailure) synchronized(failedStops) { failedStops.add(stopAndClose) }
            finished.complete(result)
            // The waiter decides reuse vs retirement, including a completion at the deadline.
            disposition.await()
            if (abandoned.get() && result.isSuccess) releaseAbandoned()
        }
        try {
            return withTimeoutOrNull(timeoutMs) { finished.await() }.also {
                if (it?.isSuccess == true) abandoned.set(false)
            }
        } finally {
            disposition.countDown()
        }
    }
}
