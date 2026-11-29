package dev.lumenara.player.api

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Shared with the native stop watchdog. Waiting never owns/cancels the native cleanup job. */
const val OUTPUT_HANDOFF_TIMEOUT_MS = 10_000L

/** Application-thread state, separate from input/progress ownership and same-engine zaps. */
class OutputHandoff(private val timeoutMs: Long = OUTPUT_HANDOFF_TIMEOUT_MS) {
    private data class Owner(val identity: Any, val kind: EngineKind, val retire: () -> Deferred<Boolean>)
    private var owner: Owner? = null
    private val mutex = Mutex()
    var generation: Long = 0
        private set

    fun register(identity: Any, kind: EngineKind, retire: () -> Deferred<Boolean>) {
        check(owner == null || owner?.identity === identity) { "Output still owned by another engine" }
        owner = Owner(identity, kind, retire)
    }

    fun released(identity: Any) {
        if (owner?.identity === identity) owner = null
    }

    /** False retirement means abandoned output. A late completion cannot reclaim the new owner. */
    suspend fun handoffTo(kind: EngineKind, replacing: Any? = null): Boolean = mutex.withLock {
        val outgoing = owner ?: return@withLock true
        if (outgoing.kind == kind && (replacing == null || outgoing.identity === replacing)) return@withLock true
        val completion = outgoing.retire()
        val released = withTimeoutOrNull(timeoutMs) { completion.await() } == true
        if (!released) generation++
        if (owner === outgoing) owner = null
        released
    }
}
