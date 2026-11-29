package dev.lumenara.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow

/** One observer per subscription. Empty collections are real results; cancellation is not one. */
internal fun <T> Flow<T>.s1TraceFirstResult(start: () -> (() -> Unit)): Flow<T> = flow {
    val complete = start()
    var first = true
    this@s1TraceFirstResult.collect { value ->
        if (first) {
            first = false
            complete()
        }
        emit(value)
    }
}
