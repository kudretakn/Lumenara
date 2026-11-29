package dev.lumenara.vlc

import dev.lumenara.player.api.wp18CloseInput
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Called under the engine mutex on IO. Only the JNI stop moves to a daemon thread. */
internal class VlcStopGuard(private val timeoutMs: Long = dev.lumenara.player.api.OUTPUT_HANDOFF_TIMEOUT_MS) {
    @Volatile var outputGeneration = 0L
        private set

    suspend fun closeInput(
        cancelReads: () -> Unit,
        stopNative: suspend () -> Boolean,
        clearMedia: () -> Unit,
        closeDescriptor: () -> Unit,
        abandon: () -> Unit,
    ) {
        var abandoned = false
        wp18CloseInput(cancelReads, {
            if (stopNative()) clearMedia() else {
                abandoned = true
                outputGeneration++
                abandon()
            }
        }, { if (!abandoned) closeDescriptor() })
    }

    suspend fun awaitStop(stopNative: () -> Unit): Boolean {
        // No parent Job: cancellation/timeout must never join or interrupt a stuck JNI call.
        // The worker captures only this player's stop, and cannot run any later cleanup.
        val completion = CompletableDeferred<Result<Unit>>()
        val result = withTimeoutOrNull(timeoutMs) {
            thread(name = "lumenara-vlc-stop", isDaemon = true) {
                completion.complete(runCatching(stopNative))
            }
            completion.await()
        } ?: return false
        result.getOrThrow()
        return true
    }
}
