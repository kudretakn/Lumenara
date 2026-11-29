package dev.lumenara.tv

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Locale

/** No mutable collection is promised stable; only these formatted scalars cross the boundary. */
@Immutable
internal data class S36HubCounts(val live: String, val movies: String, val series: String, val empty: Boolean) {
    fun caption(index: Int): String = when (index) { 0 -> live; 1 -> movies; 2 -> series; else -> "" }

    companion object {
        fun from(counts: Map<String, Int>): S36HubCounts {
            val format = NumberFormat.getIntegerInstance(Locale.forLanguageTag("tr"))
            val live = counts.getOrDefault("LIVE", 0)
            val movies = counts.getOrDefault("MOVIE", 0)
            val series = counts.getOrDefault("SERIES", 0)
            return S36HubCounts("${format.format(live)} kanal", "${format.format(movies)} film",
                "${format.format(series)} dizi", live == 0 && movies == 0 && series == 0)
        }
    }
}

/** Cold navigation is independent of shelf emissions. Placement only signals; focus runs later on Main. */
@Composable
internal fun s36HubEntryFocus(requester: FocusRequester, coldEntry: Boolean, hasHubFocus: Boolean): Modifier {
    val placed = remember(requester) { Channel<Unit>(Channel.CONFLATED) }
    val alreadyFocused by rememberUpdatedState(hasHubFocus)
    val publishPlacement = rememberDeferredUiCallback<Unit>(requester) { placed.trySend(Unit) }
    LaunchedEffect(requester, coldEntry) {
        if (coldEntry) withContext(Dispatchers.Main.immediate) {
            placed.receive()
            // A remote action before placement wins. Readiness still comes from onFocusChanged.
            // Placement is posted out of layout, so no additional frame barrier is needed.
            if (!alreadyFocused) requester.requestFocus()
        }
    }
    return Modifier.focusRequester(requester).onGloballyPositioned { publishPlacement(Unit) }
}
