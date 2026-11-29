package dev.lumenara.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Repository calls can resume an unconfined effect on their worker. Publish UI snapshots
 * on Main so the test rule's eager recomposer/frame clock cannot traverse views there.
 * Repository implementations retain their own IO/Default contexts for expensive work.
 */
@Composable
internal fun <T> produceUiState(
    initialValue: T,
    vararg keys: Any?,
    producer: suspend MutableState<T>.() -> Unit,
): State<T> {
    // Match produceState: retain the value across key changes, restart only the producer.
    val state = remember { mutableStateOf(initialValue) }
    LaunchedEffect(*keys) {
        withContext(Dispatchers.Main.immediate) { state.producer() }
    }
    return state
}
