package dev.lumenara.vlc

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The session mutex survives adapter retirement. Select the adapter only after old cleanup finishes. */
class VlcAdapterOwner<A : Any>(
    private val create: () -> A,
    private val isRetired: (A) -> Boolean,
) {
    private val mutex = Mutex()
    private var adapter: A? = null

    suspend fun <T> withAdapter(block: suspend (A) -> T): T = mutex.withLock {
        val current = adapter?.takeUnless(isRetired) ?: create().also { adapter = it }
        block(current)
    }

    suspend fun release(release: suspend (A) -> Unit) = mutex.withLock {
        val current = adapter
        adapter = null
        if (current != null) release(current)
    }
}
