@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package dev.lumenara.tv

import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Text
import coil.Coil
import coil.EventListener
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.network.HttpException
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import dev.lumenara.data.Item
import dev.lumenara.design.LumenaraTheme
import kotlinx.coroutines.CompletableDeferred
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** In-memory, bounded fixtures: no real network, repository, remote input or device timing claims. */
class S10ArtworkSlotTest {
    @get:Rule val screen = createComposeRule()

    @Test fun missingAddressesReachFullDrawInTheirFirstFallbackFrameWithoutCoil() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val previous = Coil.imageLoader(context)
        val starts = AtomicInteger()
        val errors = AtomicInteger()
        val loader = ImageLoader.Builder(context).eventListenerFactory(object : EventListener.Factory {
            override fun create(request: ImageRequest) = object : EventListener {
                override fun onStart(request: ImageRequest) { starts.incrementAndGet() }
                override fun onError(request: ImageRequest, result: ErrorResult) { errors.incrementAndGet() }
            }
        }).build()
        val firstDrawReady = AtomicReference<Boolean>()
        val events = CopyOnWriteArrayList<String>()
        val compositions = AtomicInteger()
        var hide: () -> Unit = { }
        Coil.setImageLoader(loader)
        try {
            screen.setContent {
                var shown by remember { mutableStateOf(true) }
                hide = { shown = false }
                if (shown) LumenaraTheme {
                    val hub = remember { Wp05HubDraw() }
                    SideEffect { compositions.incrementAndGet() }
                    CompositionLocalProvider(LocalWp05HubDraw provides hub) {
                        Row(Modifier.size(400.dp, 100.dp)
                            .onGloballyPositioned { hub.viewport = it.boundsInWindow() }
                            .drawWithContent {
                                drawContent()
                                firstDrawReady.compareAndSet(null, hub.artworkDrawn())
                                hub.onDraw(true, true, true, events::add)
                            }) {
                            for ((index, address) in listOf(null, "", "\t\n").withIndex()) {
                                S10ArtworkSlot(index, address, false, 100, 100,
                                    Modifier.size(100.dp).graphicsLayer { }) {
                                    Text("Fallback $index")
                                }
                            }
                            Box(Modifier.size(100.dp).graphicsLayer { }) {
                                Wp05HubChannelArtwork(Item(id = "fixture", source = "", title = "Channel",
                                    category = "", kind = "LIVE", tvgId = "", encryptedUrl = "",
                                    search = "", generation = 0, logo = ""), "  ", 100, 100)
                            }
                        }
                    }
                }
            }
            screen.waitForIdle()
            screen.onNodeWithText("Fallback 0").assertIsDisplayed()
            screen.onNodeWithText("Fallback 1").assertIsDisplayed()
            screen.onNodeWithText("Fallback 2").assertIsDisplayed()
            screen.onNodeWithText("Channel").assertIsDisplayed()
            assertEquals(true, firstDrawReady.get())
            assertEquals(1, events.count { it == "startup_hub_full_draw" })
            val baseline = compositions.get()
            repeat(2) { screen.mainClock.advanceTimeByFrame() }
            screen.waitForIdle()
            assertEquals(baseline, compositions.get())
            assertEquals(0, starts.get())
            assertEquals(0, errors.get())
        } finally {
            screen.runOnIdle { hide() }
            Coil.setImageLoader(previous)
            loader.shutdown()
        }
    }

    @Test fun realSuccessAndHttpErrorSettleOnlyTheirOwnImageSlots() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val previous = Coil.imageLoader(context)
        val releaseSuccess = CompletableDeferred<Unit>()
        val releaseError = CompletableDeferred<Unit>()
        val starts = AtomicInteger()
        val rowCompositions = AtomicInteger()
        val cards = List(2) { AtomicInteger() }
        val slots = List(2) { AtomicInteger() }
        val events = CopyOnWriteArrayList<String>()
        val loader = ImageLoader.Builder(context).eventListenerFactory(object : EventListener.Factory {
            override fun create(request: ImageRequest): EventListener {
                val delegate = S10ArtworkEvents.create(request)
                return object : EventListener by delegate {
                    override fun onStart(request: ImageRequest) {
                        starts.incrementAndGet()
                        delegate.onStart(request)
                    }
                }
            }
        }).components {
            add(Interceptor { chain ->
                if (chain.request.data == "https://s10.invalid/success") {
                    releaseSuccess.await()
                    SuccessResult(ColorDrawable(android.graphics.Color.RED), chain.request, DataSource.DISK)
                } else {
                    releaseError.await()
                    val response = Response.Builder().request(Request.Builder()
                        .url("https://s10.invalid/error").build()).protocol(Protocol.HTTP_1_1)
                        .code(503).message("fixture").build()
                    ErrorResult(null, chain.request, HttpException(response))
                }
            })
        }.build()
        var hide: () -> Unit = { }
        Coil.setImageLoader(loader)
        try {
            screen.setContent {
                var shown by remember { mutableStateOf(true) }
                hide = { shown = false }
                if (shown) LumenaraTheme {
                    val hub = remember { Wp05HubDraw() }
                    SideEffect { rowCompositions.incrementAndGet() }
                    CompositionLocalProvider(LocalWp05HubDraw provides hub) {
                        Row(Modifier.size(240.dp, 140.dp)
                            .onGloballyPositioned { hub.viewport = it.boundsInWindow() }
                            .drawWithContent { drawContent(); hub.onDraw(true, true, true, events::add) }) {
                            CountedCard("success", cards[0], slots[0])
                            CountedCard("error", cards[1], slots[1])
                        }
                    }
                }
            }
            screen.waitUntil(5_000) { starts.get() == 2 }
            screen.waitForIdle()
            assertFalse(events.contains("startup_hub_full_draw"))
            val rowBaseline = rowCompositions.get()
            val cardBaselines = cards.map { it.get() }
            val slotBaselines = slots.map { it.get() }
            screen.runOnIdle { releaseSuccess.complete(Unit) }
            screen.waitUntil(5_000) { slots[0].get() > slotBaselines[0] }
            screen.waitForIdle()
            assertFalse(events.contains("startup_hub_full_draw"))
            assertEquals(slotBaselines[1], slots[1].get())
            screen.runOnIdle { releaseError.complete(Unit) }
            screen.waitUntil(5_000) { events.contains("startup_hub_full_draw") }
            screen.onNodeWithText("error fallback").assertIsDisplayed()
            assertEquals(rowBaseline, rowCompositions.get())
            assertEquals(cardBaselines, cards.map { it.get() })
            assertEquals(2, starts.get())
            assertEquals(1, events.count { it == "startup_hub_full_draw" })
        } finally {
            screen.runOnIdle { hide() }
            releaseSuccess.cancel()
            releaseError.cancel()
            Coil.setImageLoader(previous)
            loader.shutdown()
        }
    }

    @Composable
    private fun CountedCard(name: String, cardCompositions: AtomicInteger, slotCompositions: AtomicInteger) {
        SideEffect { cardCompositions.incrementAndGet() }
        Column(Modifier.width(120.dp)) {
            Text("$name caption")
            // Focused Hub cards retain layers too: their child draw must still wake the gate.
            S10ArtworkSlot(name, "https://s10.invalid/$name", false, 100, 100,
                Modifier.size(100.dp).graphicsLayer { }) { loaded ->
                SideEffect { slotCompositions.incrementAndGet() }
                if (!loaded) Text("$name fallback")
            }
        }
    }
}
