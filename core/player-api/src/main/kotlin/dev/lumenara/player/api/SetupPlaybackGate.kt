package dev.lumenara.player.api

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Keeps setup probes behind completion of every local stream's cancellation/cleanup. */
class SetupPlaybackGate {
    private val state = MutableStateFlow(false)
    val blocked = state.asStateFlow()
    private val jobs = mutableSetOf<Job>()
    fun enterSetup() { state.value = true }
    fun leaveSetup() { state.value = false }

    suspend fun playback(block: suspend CoroutineScope.() -> Unit) = coroutineScope {
        val job = currentCoroutineContext()[Job]!!
        synchronized(jobs) {
            if (state.value) job.cancel()
            jobs += job
        }
        try {
            currentCoroutineContext().ensureActive()
            block()
        } finally { synchronized(jobs) { jobs -= job } }
    }

    suspend fun stopAndAwait() {
        check(state.value) { "Setup must block new playback before probing" }
        val active = synchronized(jobs) { jobs.toList() }
        active.forEach { it.cancel() }
        active.forEach { it.join() }
    }
}
