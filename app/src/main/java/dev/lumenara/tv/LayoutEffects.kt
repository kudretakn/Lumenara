package dev.lumenara.tv

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lazy layout publishes snapshot state while measuring. An unconfined effect can resume
 * inside that publication, even on Main; Main.immediate alone is not a layout boundary.
 * Wait for a frame before forcing another measure, retaining scrollToItem's completion
 * semantics for callers that attach/focus a restored item after the scroll.
 */
internal suspend fun LazyListState.scrollToItemAfterLayout(index: Int, offset: Int = 0) {
    withContext(Dispatchers.Main.immediate) {
        withFrameNanos { }
        scrollToItem(index, offset)
    }
}

internal suspend fun LazyGridState.scrollToItemAfterLayout(index: Int, offset: Int = 0) {
    withContext(Dispatchers.Main.immediate) {
        withFrameNanos { }
        scrollToItem(index, offset)
    }
}

/** Focus search can measure too, including beyond-bounds lazy items. */
internal suspend fun FocusRequester.requestFocusAfterLayout(): Boolean {
    return withContext(Dispatchers.Main.immediate) {
        withFrameNanos { }
        requestFocus()
    }
}

/**
 * Layout/draw/native-view callbacks must not publish snapshot state inline. Always post
 * to the view's queue (also on Main), coalesce pending values, and discard disposed work.
 * Reading the latest callback outside the layout observer also keeps its reads out of
 * the measured node's snapshot dependencies.
 */
@Composable
internal fun <T> rememberDeferredUiCallback(vararg keys: Any?, block: (T) -> Unit): (T) -> Unit {
    val view = LocalView.current
    val current by rememberUpdatedState(block)
    val callback = remember(view, *keys) {
        DeferredUiCallback<T>({ view.post(it) }, { view.removeCallbacks(it) }) { value ->
            Snapshot.withoutReadObservation { current(value) }
        }
    }
    DisposableEffect(callback) { onDispose { callback.dispose() } }
    return remember(callback) { { value -> callback.submit(value) } }
}

private class DeferredUiCallback<T>(
    private val post: (Runnable) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val consume: (T) -> Unit,
) {
    private var pending: Runnable? = null
    private var disposed = false

    fun submit(value: T) {
        if (disposed) return
        pending?.let(remove)
        val task = Runnable {
            pending = null
            if (!disposed) consume(value)
        }
        pending = task
        post(task)
    }

    fun dispose() {
        disposed = true
        pending?.let(remove)
        pending = null
    }
}

@Composable
internal fun Modifier.onSizeChangedAfterLayout(block: (IntSize) -> Unit): Modifier {
    val publish = rememberDeferredUiCallback(block = block)
    return onSizeChanged(publish)
}
