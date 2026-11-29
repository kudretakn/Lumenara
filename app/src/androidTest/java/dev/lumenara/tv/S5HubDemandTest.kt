package dev.lumenara.tv

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
            screen.waitUntil(5_000) { visible.get() != null }
            screen.runOnIdle {
                assertNull(visible.get()?.address)
                assertNull(hidden.get())
                demanded.value = true
            }
            screen.waitUntil(5_000) { hidden.get() != null }
            screen.runOnIdle { demanded.value = false }
            screen.waitUntil(5_000) { hidden.get() == null }
        } finally {
            screen.runOnUiThread { screen.activity.setContent {} }
        }
    }

    @Test fun clippedPrefetchedNavigationSurfaceDoesNotBecomeImageDemand() {
        val hub = Wp05HubDraw().apply { viewport = Rect(0f, 0f, 10_000f, 10_000f) }
        val inside = AtomicReference<Boolean>()
        val outside = AtomicReference<Boolean>()
        lateinit var reveal: MutableState<Boolean>
        try {
            screen.runOnIdle {
                reveal = mutableStateOf(false)
                screen.activity.setContent {
                    CompositionLocalProvider(LocalWp05HubDraw provides hub) {
                        Box(Modifier.size(100.dp).clipToBounds()) {
                            val (first, firstModifier) = rememberS5ArtworkDemand()
                            Box(Modifier.size(40.dp).then(firstModifier))
                            val (second, secondModifier) = rememberS5ArtworkDemand()
                            Box(Modifier.offset(x = if (reveal.value) 50.dp else 200.dp)
                                .size(40.dp).then(secondModifier))
                            SideEffect { inside.set(first.visible); outside.set(second.visible) }
                        }
                    }
                }
            }
            screen.waitUntil(5_000) { inside.get() == true && outside.get() == false }
            screen.runOnIdle { reveal.value = true }
            screen.waitUntil(5_000) { outside.get() == true }
        } finally {
            screen.runOnUiThread { screen.activity.setContent {} }
        }
    }
}
