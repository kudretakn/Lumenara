package dev.lumenara.tv

import androidx.activity.ComponentActivity
import android.os.Looper
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class LayoutReentrancyTest {
    @get:Rule val screen = createAndroidComposeRule<ComponentActivity>()

    @Test fun nativeOutputWaitsForAttachedLayoutAndResumesBeyondViewCallbacks() {
        lateinit var output: android.widget.FrameLayout
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val completed = CompletableDeferred<Unit>()
        var inLayout = false
        try {
            screen.runOnUiThread {
                output = object : android.widget.FrameLayout(screen.activity) {
                    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                        inLayout = true
                        try { super.onLayout(changed, left, top, right, bottom) }
                        finally { inLayout = false }
                    }
                }
                scope.launch {
                    output.awaitAttachedLayout()
                    assertFalse("Native attachment must run beyond layout", inLayout)
                    assertTrue(output.isAttachedToWindow && output.width > 0 && output.height > 0)
                    completed.complete(Unit)
                }
                assertFalse("Factory creation alone is not output readiness", completed.isCompleted)
            }
            screen.setContent { AndroidView(factory = { output }, modifier = Modifier.fillMaxSize()) }
            screen.waitUntil(5_000) { completed.isCompleted }
            val readyAgain = CompletableDeferred<Unit>()
            screen.runOnUiThread {
                // An already laid-out view must not wait for a future bounds change.
                scope.launch { output.awaitAttachedLayout(); readyAgain.complete(Unit) }
                assertFalse("Even ready views resume beyond the calling callback", readyAgain.isCompleted)
            }
            screen.waitUntil(5_000) { readyAgain.isCompleted }
        } finally {
            screen.runOnUiThread { scope.cancel() }
        }
    }

    @Test fun listRestorationResumedInsideMeasureWaitsBeforeForcingLayout() = restore(grid = false)
    @Test fun gridRestorationResumedInsideMeasureWaitsBeforeForcingLayout() = restore(grid = true)

    private fun restore(grid: Boolean) {
        val listState = LazyListState()
        val gridState = LazyGridState()
        val target = FocusRequester()
        val signal = Channel<Unit>(Channel.RENDEZVOUS)
        val height = mutableIntStateOf(200)
        var armed = false
        var measuring = false
        var resumedInsideMeasure = false
        var completed = false
        var restoredViewport: Pair<Int, Int>? = null
        try {
            screen.setContent {
                LaunchedEffect(Unit) {
                    // Explicitly unconfined even if the rule's default dispatcher changes.
                    // A channel makes the layout-time resumption deterministic, independent
                    // of snapshot apply-notification timing or a Room executor race.
                    withContext(Dispatchers.Unconfined) {
                        signal.receive()
                        resumedInsideMeasure = measuring
                        if (grid) gridState.scrollToItemAfterLayout(20, 13)
                        else listState.scrollToItemAfterLayout(20, 13)
                        assertFalse("Scroll must finish outside the measure callback", measuring)
                        restoredViewport = if (grid)
                            gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
                        else listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                        target.requestFocusAfterLayout()
                        completed = true
                    }
                }
                val probe = Modifier.fillMaxWidth().height(height.intValue.dp).layout { measurable, constraints ->
                    measuring = true
                    try {
                        val child = measurable.measure(constraints)
                        if (armed) {
                            armed = false
                            check(signal.trySend(Unit).isSuccess)
                        }
                        layout(child.width, child.height) { child.place(0, 0) }
                    } finally { measuring = false }
                }
                Box(probe) {
                    if (grid) LazyVerticalGrid(GridCells.Fixed(1), Modifier.fillMaxSize(), state = gridState) {
                        items(50) { index ->
                            Box(cell(index, target))
                        }
                    } else LazyColumn(Modifier.fillMaxSize(), state = listState) {
                        items(50) { index ->
                            Box(cell(index, target))
                        }
                    }
                }
            }
            screen.runOnIdle {
                armed = true
                height.intValue = 240
            }
            screen.waitUntil(5_000) { completed }
            screen.runOnIdle {
                assertTrue("The effect must actually resume within measure", resumedInsideMeasure)
                assertEquals("Restore the exact index and pixel offset", 20 to 13, restoredViewport)
            }
            screen.onNodeWithTag("layout-return-target").assertIsFocused()
        } finally {
            signal.close()
        }
    }

    private fun cell(index: Int, target: FocusRequester): Modifier =
        Modifier.fillMaxWidth().height(48.dp).then(
            if (index == 20) Modifier.testTag("layout-return-target").focusRequester(target).focusable()
            else Modifier,
        )

    @Test fun workerCompletionPublishesUiStateOnMainWithUnconfinedEffects() {
        val result = CompletableDeferred<Int>()
        val publicationThread = AtomicReference<Thread>()
        val worker = Executors.newSingleThreadExecutor()
        var displayed = 0
        try {
            screen.setContent {
                val displayedValue by produceUiState(0) {
                    val received = result.await()
                    publicationThread.set(Thread.currentThread())
                    value = received
                }
                SideEffect { displayed = displayedValue }
                Box(Modifier.height((48 + displayedValue).dp).layout { measurable, constraints ->
                    assertSame("View traversal must stay on Main", Looper.getMainLooper().thread, Thread.currentThread())
                    val child = measurable.measure(constraints)
                    layout(child.width, child.height) { child.place(0, 0) }
                })
            }
            screen.runOnIdle { worker.execute { result.complete(1) } }
            screen.waitUntil(5_000) { displayed == 1 }
            assertSame("Worker results must publish on Main", Looper.getMainLooper().thread, publicationThread.get())
        } finally {
            worker.shutdownNow()
            result.cancel()
        }
    }

    @Test fun ioFlowEmissionsCollectOnMainWithUnconfinedEffects() {
        val result = CompletableDeferred<Int>()
        val collectorThread = AtomicReference<Thread>()
        val rows = flow { emit(result.await()) }.flowOn(Dispatchers.IO)
            .onEach { collectorThread.set(Thread.currentThread()) }
        var displayed: Int? = null
        try {
            screen.setContent {
                val value by rows.collectAsLoadingState()
                SideEffect { displayed = value }
                Box(Modifier.height((48 + (value ?: 0)).dp).layout { measurable, constraints ->
                    assertSame("IO results must not move view traversal off Main", Looper.getMainLooper().thread, Thread.currentThread())
                    val child = measurable.measure(constraints)
                    layout(child.width, child.height) { child.place(0, 0) }
                })
            }
            screen.runOnIdle { result.complete(1) }
            screen.waitUntil(5_000) { displayed == 1 }
            assertSame("Collection after flowOn(IO) must return to Main", Looper.getMainLooper().thread, collectorThread.get())
        } finally {
            result.cancel()
        }
    }

    @Test fun measuredSizeIsPublishedAfterMeasureAndPendingPublicationIsCancelledOnDispose() {
        var measuring = false
        var publications = 0
        var submit: ((Int) -> Unit)? = null
        screen.setContent {
            submit = rememberDeferredUiCallback { _: Int -> publications++ }
            Box(Modifier.layout { measurable, constraints ->
                measuring = true
                try {
                    val child = measurable.measure(constraints)
                    layout(child.width, child.height) { child.place(0, 0) }
                } finally { measuring = false }
            }.onSizeChangedAfterLayout {
                assertFalse("Publishing size inline can resume a measuring effect", measuring)
                publications++
            }.height(48.dp))
        }
        screen.waitUntil(5_000) { publications > 0 }
        screen.runOnUiThread {
            val before = publications
            checkNotNull(submit)(1)
            assertEquals("Callbacks must enqueue even on Main", before, publications)
        }
        screen.waitForIdle()
        val beforeDisposal = publications
        screen.runOnUiThread {
            checkNotNull(submit)(2)
            // Dispose synchronously before the queued publication can execute.
            screen.activity.setContentView(ComposeView(screen.activity).apply {
                setContent { Box(Modifier.height(1.dp)) }
            })
        }
        screen.waitForIdle()
        assertEquals("Disposed layout callbacks must not publish", beforeDisposal, publications)
    }
}
