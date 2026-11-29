package dev.lumenara.tv

import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.lumenara.data.*
import dev.lumenara.design.LumenaraTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real remote/engine integration. Requires the two number-controller caller lines in Deferred. */
class Q7PlaybackScopeTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun media3NumbersKeepFullSearchScopeAndGuideSelectionKeepsZappingScope() = journey("Media3")
    @Test fun vlcNumbersKeepFullSearchScopeAndGuideSelectionKeepsZappingScope() = journey("VLC")

    private fun journey(engine: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val repo = Repository.get(instrumentation.targetContext)
        val prefs = Preferences(instrumentation.targetContext)
        val saved = runBlocking { listOf("engine", "fallback", "recent_live").associateWith { prefs.text(it).first() } }
        val name = "Q7 scope $engine ${System.nanoTime()}"
        val bytes = instrumentation.context.assets.open("lumenara-test.ts").use { it.readBytes() }
        var source: String? = null
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/list" -> MockResponse().setBody(buildString {
                        appendLine("#EXTM3U")
                        repeat(224) { index ->
                            val category = if (index == 1 || index == 3) "Other" else "News"
                            val suffix = if (index % 4 == 2) "Drop" else "Keep"
                            appendLine("#EXTINF:-1 group-title=\"$category\",Q7 %03d $suffix".format(index))
                            appendLine(server.url("/live/$index.ts"))
                        }
                    })
                    request.path?.endsWith(".ts") == true -> MockResponse()
                        .setHeader("Content-Type", "video/mp2t").setBody(Buffer().write(bytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
            try {
                val rows = runBlocking {
                    prefs.set("engine", engine)
                    prefs.set("fallback", "Kapalı")
                    prefs.set("recent_live", "")
                    repo.add(name, SourceSpec(server.url("/list").toString(), true))
                    source = repo.library.snapshot().single { it.name == name }.id
                    repo.livePage(checkNotNull(source), "", "", "", 224, 0).first()
                }
                assertEquals(224, rows.size)
                val scope = Q7LiveScope.list(checkNotNull(source), "News", "keep")
                val members = rows.filter { it.category == "News" && it.search.contains("keep") }
                val initialRows = members.take(LIVE_PAGE_SIZE)
                val model = screen.runOnUiThread { ViewModelProvider(screen.activity)[LibraryModel::class.java] }
                // In-window, beyond all five retained pages, and outside the current list.
                for (targetIndex in listOf(4, 220, 1)) {
                    val target = rows[targetIndex]
                    val expectedScope = if (targetIndex == 1) Q7LiveScope.ownCategory(target) else scope
                    val expected = if (targetIndex == 1) rows.filter { it.category == "Other" } else members
                    val next = expected[expected.indexOfFirst { it.id == target.id } + 1]
                    var actualGroup: List<Item>? = null
                    screen.runOnUiThread {
                        screen.activity.setContent {
                            LumenaraTheme { key(targetIndex) {
                                var selected by remember { mutableStateOf(rows[0]) }
                                var group by remember { mutableStateOf<List<Item>>(LiveChannelGroup(initialRows, scope)) }
                                SideEffect { actualGroup = group }
                                Box(Modifier.fillMaxSize().testTag("q7-player").semantics { stateDescription = selected.id }) {
                                    Playback(model, selected, group, { selected = it }, {}, { group = it })
                                }
                            } }
                        }
                    }
                    screen.wp21AwaitLiveFrame(rows[0].id)
                    if (targetIndex == 220) {
                        assertFalse(initialRows.any { it.id == target.id })
                        assertTrue(members.indexOf(target) > 5 * LIVE_PAGE_SIZE)
                    }
                    // Numbering is the full source order; it is never the search-result index.
                    for (digit in (targetIndex + 1).toString()) {
                        val key = when (digit) {
                            '0' -> Key.Zero; '1' -> Key.One; '2' -> Key.Two; '3' -> Key.Three; '4' -> Key.Four
                            '5' -> Key.Five; '6' -> Key.Six; '7' -> Key.Seven; '8' -> Key.Eight; else -> Key.Nine
                        }
                        screen.dpad(key)
                    }
                    screen.ok()
                    awaitSelected(target.id)
                    screen.wp21AwaitLiveFrame(target.id)
                    screen.runOnIdle { assertEquals(expectedScope, (actualGroup as LiveChannelGroup).scope) }
                    screen.dpad(Key.DirectionLeft)
                    screen.wp21AwaitNode(hasTestTag("live-channel-${target.id}") and isFocused())
                    screen.onNodeWithTag("mini-guide-scope").assertTextEquals(expectedScope.title)
                    screen.onNodeWithContentDescription("Önceki kategori").assertDoesNotExist()
                    screen.onNodeWithContentDescription("Sonraki kategori").assertDoesNotExist()
                    screen.onNodeWithTag("live-channel-${rows[2].id}").assertDoesNotExist()
                    screen.onNodeWithTag("live-channel-${next.id}").assertExists()
                    screen.back()
                    // Native CHANNEL keys must preserve the same scope before any guide selection.
                    UiDevice.getInstance(instrumentation).pressKeyCode(KeyEvent.KEYCODE_CHANNEL_DOWN)
                    awaitSelected(next.id)
                    screen.wp21AwaitLiveFrame(next.id)
                    UiDevice.getInstance(instrumentation).pressKeyCode(KeyEvent.KEYCODE_CHANNEL_UP)
                    awaitSelected(target.id)
                    screen.wp21AwaitLiveFrame(target.id)
                    screen.dpad(Key.DirectionLeft)
                    screen.wp21AwaitNode(hasTestTag("live-channel-${target.id}") and isFocused())
                    screen.dpad(Key.DirectionDown)
                    screen.wp21AwaitNode(hasTestTag("live-channel-${next.id}") and isFocused())
                    screen.ok()
                    awaitSelected(next.id)
                    screen.wp21AwaitLiveFrame(next.id)
                    screen.runOnIdle { assertEquals(expectedScope, (actualGroup as LiveChannelGroup).scope) }
                    UiDevice.getInstance(instrumentation).pressKeyCode(KeyEvent.KEYCODE_CHANNEL_UP)
                    awaitSelected(target.id)
                    screen.wp21AwaitLiveFrame(target.id)
                    screen.dpad(Key.DirectionLeft)
                    screen.wp21AwaitNode(hasTestTag("live-channel-${target.id}") and isFocused())
                    screen.onNodeWithTag("mini-guide-scope").assertTextEquals(expectedScope.title)
                    screen.back()
                }
            } finally {
                screen.runOnUiThread { screen.activity.setContent {} }
                runBlocking {
                    saved.forEach { (key, value) -> prefs.set(key, value) }
                    source?.let { repo.remove(it) }
                }
            }
        }
    }

    private fun awaitSelected(id: String) = screen.wp21AwaitNode(hasTestTag("q7-player") and
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, id))
}
