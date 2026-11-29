package dev.lumenara.tv

import androidx.activity.compose.setContent
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Button
import androidx.tv.material3.Text
import dev.lumenara.data.*
import dev.lumenara.design.FocusCard
import dev.lumenara.design.LumenaraTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class S36HubFocusTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun delayedPlacementFocusesTheTargetAndLaterHistoryEmissionsDoNotStealFocus() {
        lateinit var placed: MutableState<Boolean>
        lateinit var history: MutableIntState
        try {
            screen.runOnUiThread {
                placed = mutableStateOf(false)
                history = mutableIntStateOf(0)
                screen.activity.setContent {
                    LumenaraTheme {
                        val requester = remember { FocusRequester() }
                        var hasFocus by remember { mutableStateOf(false) }
                        val entry = s36HubEntryFocus(requester, true, hasFocus)
                        Column(Modifier.onFocusChanged { hasFocus = it.hasFocus }.focusGroup()) {
                            Text("History ${history.intValue}")
                            if (placed.value) FocusCard({}, entry.width(180.dp).testTag("s36-entry")) { Text("Entry") }
                            FocusCard({}, Modifier.width(180.dp).testTag("s36-other")) { Text("Other") }
                        }
                    }
                }
            }
            screen.onNodeWithTag("s36-entry").assertDoesNotExist()
            repeat(3) { screen.runOnIdle { history.intValue++ } }
            screen.runOnIdle { placed.value = true; history.intValue++ }
            awaitFocus(hasTestTag("s36-entry"))
            screen.onNodeWithTag("s36-other").performSemanticsAction(SemanticsActions.RequestFocus)
            awaitFocus(hasTestTag("s36-other"))
            repeat(3) { screen.runOnIdle { history.intValue++ } }
            screen.onNodeWithTag("s36-other").assertIsFocused()
        } finally { screen.runOnUiThread { screen.activity.setContent {} } }
    }

    @Test fun existingHubFocusWinsWhenTheEntryTargetIsPlacedLater() {
        lateinit var placed: MutableState<Boolean>
        try {
            screen.runOnUiThread {
                placed = mutableStateOf(false)
                screen.activity.setContent {
                    LumenaraTheme {
                        val requester = remember { FocusRequester() }
                        var hasFocus by remember { mutableStateOf(false) }
                        val entry = s36HubEntryFocus(requester, true, hasFocus)
                        Column(Modifier.onFocusChanged { hasFocus = it.hasFocus }.focusGroup()) {
                            if (placed.value) FocusCard({}, entry.width(180.dp).testTag("s36-entry")) { Text("Entry") }
                            FocusCard({}, Modifier.width(180.dp).testTag("s36-other")) { Text("Other") }
                        }
                    }
                }
            }
            screen.onNodeWithTag("s36-other").performSemanticsAction(SemanticsActions.RequestFocus)
            awaitFocus(hasTestTag("s36-other"))
            screen.runOnIdle { placed.value = true }
            screen.onNodeWithTag("s36-entry").assertExists()
            screen.waitForIdle()
            screen.onNodeWithTag("s36-other").assertIsFocused()
        } finally { screen.runOnUiThread { screen.activity.setContent {} } }
    }

    @Test fun sourceAndHistoryUpdatesKeepFocusAndHorizontalMovementDoesNotScrollVertically() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = Repository.get(context)
        val prefs = Preferences(context)
        val source = "s36-hub-${System.nanoTime()}"
        val empty = "$source-empty"
        val channels = (1..8).map { item(source, "live-$it", "LIVE") }
        val movie = item(source, "movie", "MOVIE")
        val savedRecent = runBlocking { prefs.text("recent_live").first() }
        lateinit var selectedSource: MutableState<String>
        var model: LibraryModel? = null
        try {
            runBlocking {
                repo.library.save(Source(source, source, "", false, 0, 9))
                repo.library.save(Source(empty, empty, "", false, 0, 0))
                repo.library.save(channels + movie)
                repo.library.save(Mark(movie.id, position = 10, duration = 100, updated = 1))
                prepareTestCatalog(repo, source)
                prepareTestCatalog(repo, empty)
                channels.reversed().forEach { prefs.recordLive(it.id) }
            }
            screen.runOnUiThread {
                model = LibraryModel(dagger.Lazy { repo }, prefs).also { it.selectHubSource(source) }
                selectedSource = mutableStateOf(source)
            }
            screen.waitUntil(10_000) { model?.startInSetup?.value != null }
            screen.runOnUiThread {
                screen.activity.setContent {
                    LumenaraTheme {
                        var home by remember { mutableStateOf(true) }
                        val saved = rememberSaveableStateHolder()
                        if (home) saved.SaveableStateProvider("home") {
                            Home(checkNotNull(model), selectedSource.value, open = { home = false },
                                play = { _, _ -> home = false }, lastCard = LibraryRoute.Movies.id, navigate = {})
                        } else Button(onClick = { home = true }) { Text("S36 return") }
                    }
                }
            }
            awaitFocus(hasTestTag("hub-Filmler"))
            screen.onNodeWithTag("hub-Ayarlar").performSemanticsAction(SemanticsActions.RequestFocus)
            awaitFocus(hasTestTag("hub-Ayarlar"))
            runBlocking {
                repo.library.save(Mark(movie.id, position = 20, duration = 100, updated = 2))
                prefs.recordLive(channels.last().id)
            }
            screen.waitForIdle()
            screen.onNodeWithTag("hub-Ayarlar").assertIsFocused()
            screen.runOnIdle { selectedSource.value = empty }
            screen.waitUntil(10_000) {
                screen.onAllNodes(hasTestTag("hub-Filmler") and hasText("0 film")).fetchSemanticsNodes().isNotEmpty()
            }
            screen.onNodeWithTag("hub-Ayarlar").assertIsFocused()
            screen.onNodeWithTag("channel-shelf-Son kanal").assertDoesNotExist()
            screen.runOnIdle { selectedSource.value = source }
            val shelf = hasTestTag("channel-shelf-Son kanal")
            screen.waitUntil(10_000) { screen.onAllNodes(shelf).fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithTag("hub").performScrollToNode(shelf)
            val first = hasTestTag("live-channel-${channels.last().id}")
            val second = hasTestTag("live-channel-${channels.first().id}")
            screen.onNode(first).performSemanticsAction(SemanticsActions.RequestFocus)
            awaitFocus(first)
            screen.waitForIdle()
            val position = screen.onNodeWithTag("hub").fetchSemanticsNode().config[ScrollPositionKey]
            val top = screen.onNodeWithTag("hub-title-${channels.first().id}", useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot.top
            screen.dpad(Key.DirectionRight)
            awaitFocus(second)
            screen.waitForIdle()
            assertEquals(position, screen.onNodeWithTag("hub").fetchSemanticsNode().config[ScrollPositionKey])
            assertEquals(top, screen.onNodeWithTag("hub-title-${channels.first().id}", useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot.top, .5f)
            screen.ok()
            screen.waitUntil(10_000) { screen.onAllNodesWithText("S36 return").fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithText("S36 return").performSemanticsAction(SemanticsActions.RequestFocus)
            screen.ok()
            awaitFocus(second)
        } finally {
            screen.runOnUiThread { screen.activity.setContent {}; model?.viewModelScope?.cancel() }
            runBlocking { prefs.set("recent_live", savedRecent); repo.remove(source); repo.remove(empty) }
        }
    }

    private fun awaitFocus(matcher: SemanticsMatcher) {
        screen.waitUntil(10_000) { screen.onAllNodes(matcher and isFocused()).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun item(source: String, id: String, kind: String) =
        Item("$source-$id", source, "S36 $id", "Fixture", kind, "", "", "", 1, "")
}
