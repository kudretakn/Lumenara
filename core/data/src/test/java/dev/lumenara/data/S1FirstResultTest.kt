package dev.lumenara.data

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class S1FirstResultTest {
    @Test fun emptyHistoryCompletesTimingBeforeDownstreamAndUpdatesDoNotRepeatIt() = runTest {
        val order = mutableListOf<String>()
        val empty = emptyList<String>()
        val populated = listOf("fixture")
        val results = flowOf(empty, populated).s1TraceFirstResult {
            order.add("subscribe")
            val completed: () -> Unit = { order.add("result") }
            completed
        }.onEach { order.add("downstream") }.toList()
        assertSame(empty, results[0])
        assertSame(populated, results[1])
        assertEquals(listOf("subscribe", "result", "downstream", "downstream"), order)
    }
    @Test fun cancelledSubscriptionDoesNotCompleteAndResubscriptionGetsItsOwnObserver() = runTest {
        val release = CompletableDeferred<Unit>()
        var subscriptions = 0
        var completions = 0
        val observed = flow { release.await(); emit(emptyList<String>()) }.s1TraceFirstResult {
            subscriptions++
            val completed: () -> Unit = { completions++ }
            completed
        }
        val cancelled = launch { observed.collect() }
        runCurrent()
        cancelled.cancelAndJoin()
        assertEquals(1, subscriptions)
        assertEquals(0, completions)
        val resumed = async { observed.first() }
        runCurrent()
        assertEquals(2, subscriptions)
        release.complete(Unit)
        assertTrue(resumed.await().isEmpty())
        assertEquals(1, completions)
    }
    @Test fun failedQueryNeverBecomesAReadyResultAndItsFailureIsPreserved() = runTest {
        val failure = IllegalStateException("fixture")
        var completed = false
        val observed = flow<List<String>> { throw failure }.s1TraceFirstResult {
            val result: () -> Unit = { completed = true }
            result
        }
        assertSame(failure, runCatching { observed.first() }.exceptionOrNull())
        assertFalse(completed)
    }
}
