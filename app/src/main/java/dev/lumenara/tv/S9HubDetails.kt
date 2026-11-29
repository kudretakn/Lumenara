package dev.lumenara.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow

/**
 * A closed Hub detail gate needs only its placeholder, not a lifecycle observer or coroutine.
 * Leaving the gate disposes the collector; entering again starts with the initial value.
 * While enabled, retain the last value across query changes (for example the EPG clock tick),
 * just like collectAsStateWithLifecycle. Callers keep card identity in their lazy item keys.
 * Snapshot publication stays on Main.
 */
@Composable
internal fun <T> s9HubDetailState(
    enabled: Boolean,
    initialValue: T,
    vararg keys: Any?,
    flow: () -> Flow<T>,
): State<T> {
    if (!enabled) return remember(initialValue) { mutableStateOf(initialValue) }
    val upstream = remember(*keys) { flow() }
    return upstream.collectAsStateWithLifecycle(initialValue, context = Dispatchers.Main.immediate)
}
