package dev.lumenara.tv

import android.view.KeyEvent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import dev.lumenara.catalog.*
import dev.lumenara.data.Item
import dev.lumenara.design.Panel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first

/** Retry jobs belong to the mounted stream, and never survive a channel/engine change. */
@Stable
internal class LiveRetry(private val scope: CoroutineScope, private val preview: Boolean,
    private val ownership: PlaybackOwnership? = null) {
    var count by mutableIntStateOf(ownership?.item?.retryCount ?: 0)
        private set
    var reconnecting by mutableStateOf(false)
        private set
    var generation by mutableIntStateOf(ownership?.item?.retryGeneration ?: 0)
        private set
    private var pending: Job? = null
    fun failed(): Boolean {
        if (pending?.isActive == true) return true
        val wait = liveRetryDelay(count, preview) ?: run { reconnecting = false; return false }
        count++
        ownership?.item?.retryCount = count
        reconnecting = true
        pending = scope.launch(Dispatchers.Main.immediate) {
            delay(wait)
            requireMainThread()
            generation++
            ownership?.item?.retryGeneration = generation
        }
        return true
    }
    fun stop() { pending?.cancel(); pending = null; reconnecting = false }
    fun playing() { stop(); count = 0; ownership?.item?.retryCount = 0 }
    fun manual() { playing(); generation++; ownership?.item?.retryGeneration = generation }
    fun dispose() { pending?.cancel() }
}

@Composable
internal fun rememberLiveRetry(id: String, preview: Boolean = false, ownership: PlaybackOwnership? = null): LiveRetry {
    val scope = rememberCoroutineScope { Dispatchers.Main.immediate }
    val retry = remember(id, preview, ownership) { LiveRetry(scope, preview, ownership) }
    DisposableEffect(retry) { onDispose { retry.dispose() } }
    return retry
}

@Composable
internal fun BoxScope.Reconnecting(retry: LiveRetry) {
    if (retry.reconnecting) Panel(Modifier.align(Alignment.TopStart).padding(48.dp, 27.dp)
        .testTag("live-reconnecting")) {
        Text("Yeniden bağlanıyor… (${retry.count}/5)", Modifier.padding(12.dp))
    }
}

@Composable
internal fun liveChannelNumbers(model: LibraryModel, source: String, rows: List<Item>): Map<String, Int> {
    val ids = rows.map { it.id }.distinct()
    // IO emissions must not publish snapshots on the test rule's unconfined dispatcher.
    val numbers by remember(source, rows) { model.repo.liveChannelNumbers(source, ids) }
        .collectAsStateWithLifecycle(emptyMap(), context = Dispatchers.Main.immediate)
    return numbers
}

@Stable
internal class LiveNumberControl {
    var input by mutableStateOf(NumberInput())
        private set
    var selectPrevious: () -> Unit = {}
    var selectNumber: (Int) -> Unit = {}
    fun apply(transition: NumberTransition) {
        input = transition.state
        when (val command = transition.command) {
            NumberCommand.Previous -> selectPrevious()
            is NumberCommand.Select -> selectNumber(command.number)
            null -> Unit
        }
    }
    fun markMissing() { input = input.missing(System.currentTimeMillis()) }
    fun key(key: KeyEvent): Boolean {
        val code = key.keyCode
        val digit = when (code) {
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0
            else -> null
        }
        val last = code == KeyEvent.KEYCODE_LAST_CHANNEL
        val confirm = input.digits.isNotEmpty() && code in listOf(KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
        if (digit == null && !last && !confirm) return false
        if (key.action == KeyEvent.ACTION_UP) when {
            digit != null -> apply(input.digit(digit, System.currentTimeMillis()))
            last -> apply(NumberTransition(NumberInput(), NumberCommand.Previous))
            confirm -> apply(input.confirm())
        }
        return true
    }
}

@Composable
internal fun rememberLiveNumberControl(model: LibraryModel, source: String,
    currentId: String? = null, select: (Item, List<Item>) -> Unit): LiveNumberControl {
    return rememberLiveNumberControl(model, source, currentId, null, select)
}

/** Only playback callers supply a group. Browsing/last-channel launches use the target category. */
@Composable
internal fun rememberLiveNumberControl(model: LibraryModel, source: String, currentId: String?,
    group: List<Item>?, select: (Item, List<Item>) -> Unit): LiveNumberControl {
    val state = remember(source) { LiveNumberControl() }
    val scope = rememberCoroutineScope { Dispatchers.Main.immediate }
    var selection by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(state) { onDispose { selection?.cancel() } }
    val currentSelect by rememberUpdatedState(select)
    val currentIdState by rememberUpdatedState(currentId)
    val currentGroup by rememberUpdatedState(group)
    SideEffect {
        state.selectPrevious = {
            selection?.cancel()
            selection = scope.launch {
                val target = model.repo.recentLive("").first()
                    .firstOrNull { currentIdState != null && it.id != currentIdState }
                if (target == null) state.markMissing()
                else { Perf.mark("channel"); currentSelect(target, LiveChannelGroup(listOf(target), target.source)) }
            }
        }
        state.selectNumber = { number ->
            selection?.cancel()
            selection = scope.launch {
                Perf.mark("channel")
                val target = model.repo.liveChannel(number, source)
                if (target == null) state.markMissing()
                else {
                    val playing = currentIdState?.let { id -> currentGroup?.firstOrNull { it.id == id }
                        ?: model.repo.library.item(id) }
                    val current = playing?.let { q7PlaybackScope(it, currentGroup) }
                    val resolved = q7ResolveNumberScope(target, current) { filter, id ->
                        q7ScopeContains(model, filter, id)
                    }
                    currentSelect(target, LiveChannelGroup(listOf(target), resolved))
                }
            }
        }
    }
    LaunchedEffect(state, state.input.deadline, state.input.missingUntil) {
        val deadline = if (state.input.digits.isNotEmpty()) state.input.deadline else state.input.missingUntil
        if (deadline > 0) {
            // NumberInput deadlines use wall time. A Compose/test-clock delay can
            // finish early, leaving the same deadline with no effect to restart.
            val now = wallClockTicks(50).first { it >= deadline }
            state.apply(state.input.tick(now))
        }
    }
    return state
}

@Composable
internal fun BoxScope.NumberEntry(state: LiveNumberControl) {
    val text = state.input.digits.ifEmpty { if (state.input.missingUntil > 0) "Kanal yok" else "" }
    if (text.isNotEmpty()) Panel(Modifier.align(Alignment.TopEnd).padding(48.dp, 27.dp)
        .testTag("live-number-entry")) { Text(text, Modifier.padding(16.dp)) }
}
