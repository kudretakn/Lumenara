package dev.lumenara.tv

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import dev.lumenara.data.Item
import dev.lumenara.design.LumenaraTheme
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class S5HubDemandTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private val demandTimeoutMillis = 30_000L

    private data class DemandSnapshot(val visible: Boolean, val size: IntSize) {
        val placed: Boolean get() = size.width > 0 && size.height > 0
    }

    @Test fun hiddenAddressesWaitForDemandAndVisibleAddressesWaitOnlyForShell() {
        val hub = Wp05HubDraw()
        lateinit var demanded: MutableState<Boolean>
        val visible = AtomicReference<Wp05HubImage?>()
        val hidden = AtomicReference<Wp05HubImage?>()
        val item = Item(id = "s5-empty", source = "", title = "Fixture", category = "", kind = "LIVE",
            tvgId = "", encryptedUrl = "", search = "", generation = 0, logo = "")
        try {
            screen.runOnIdle {
                demanded = mutableStateOf(false)
                val model = ViewModelProvider(screen.activity)[LibraryModel::class.java]
                screen.activity.setContent {
                    LumenaraTheme {
                        S5HubArtworkScope(model, hub) {
                            val first = s5HubImage(model, item, S36ArtworkSurface.CHANNEL, true)
                            val second = s5HubImage(model, item, S36ArtworkSurface.CHANNEL, demanded.value)
                            SideEffect { visible.set(first); hidden.set(second) }
                        }
                    }
                }
            }
            screen.runOnIdle { assertNull(visible.get()); assertNull(hidden.get()) }
            // No populated/local gate: a shell draw alone admits local address setup.
            screen.runOnIdle { hub.onDraw(false, false, false) {} }
            screen.waitUntil(demandTimeoutMillis) { visible.get() != null }
            screen.runOnIdle {
                assertNull(visible.get()?.address)
                assertNull(hidden.get())
                demanded.value = true
            }
            screen.waitUntil(demandTimeoutMillis) { hidden.get() != null }
            screen.runOnIdle { demanded.value = false }
            screen.waitUntil(demandTimeoutMillis) { hidden.get() == null }
        } finally {
            screen.runOnUiThread { screen.activity.setContent {} }
        }
    }

    @Test fun clippedPrefetchedNavigationSurfaceDoesNotBecomeImageDemand() {
        val hub = Wp05HubDraw().apply { viewport = Rect(0f, 0f, 10_000f, 10_000f) }
        val inside = AtomicReference<DemandSnapshot>()
        val outside = AtomicReference<DemandSnapshot>()
        lateinit var reveal: MutableState<Boolean>
        try {
            screen.runOnIdle {
                reveal = mutableStateOf(false)
                screen.activity.setContent {
                    CompositionLocalProvider(LocalWp05HubDraw provides hub) {
                        // The Activity root can impose exact window constraints. Let this
                        // container consume them so the clipping parent can really be 100 dp.
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.size(100.dp).clipToBounds().testTag("s5-demand-clip")) {
                                val (first, firstModifier) = rememberS5ArtworkDemand()
                                Box(Modifier.size(40.dp).then(firstModifier))
                                val (second, secondModifier) = rememberS5ArtworkDemand()
                                Box(Modifier.offset(x = if (reveal.value) 50.dp else 200.dp)
                                    .size(40.dp).then(secondModifier))
                                // Read during composition so deferred layout publications invalidate
                                // this scope, just as they do for HubNavigationCard. Reads only inside
                                // SideEffect would leave these probes stuck at the initial false.
                                val firstSnapshot = DemandSnapshot(first.visible, first.size)
                                val secondSnapshot = DemandSnapshot(second.visible, second.size)
                                SideEffect { inside.set(firstSnapshot); outside.set(secondSnapshot) }
                            }
                        }
                    }
                }
            }
            // A hidden default is not evidence of clipping: both composed surfaces must
            // publish their measured sizes before checking the visibility decision.
            screen.waitUntil(conditionDescription = "both navigation surfaces publish layout demand",
                timeoutMillis = demandTimeoutMillis) {
                inside.get()?.placed == true && outside.get()?.placed == true
            }
            screen.onNodeWithTag("s5-demand-clip")
                .assertWidthIsEqualTo(100.dp).assertHeightIsEqualTo(100.dp)
            screen.runOnIdle {
                assertTrue("The surface inside the clip must demand artwork", inside.get().visible)
                assertFalse("The composed surface outside the clip must stay hidden", outside.get().visible)
                reveal.value = true
            }
            screen.waitUntil(conditionDescription = "revealed navigation surface demands artwork",
                timeoutMillis = demandTimeoutMillis) { outside.get()?.visible == true }
            screen.runOnIdle { reveal.value = false }
            screen.waitUntil(conditionDescription = "clipped navigation surface stops demanding artwork",
                timeoutMillis = demandTimeoutMillis) { outside.get()?.visible == false }
        } finally {
            screen.runOnUiThread { screen.activity.setContent {} }
        }
    }
}
