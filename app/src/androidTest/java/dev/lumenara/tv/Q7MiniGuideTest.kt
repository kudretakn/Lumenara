package dev.lumenara.tv

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.data.*
import dev.lumenara.design.LumenaraTheme
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class Q7MiniGuideTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun categorySearchShelvesStandaloneAndAllKeepTheirScopeAndCurrentFocus() {
        val repo = Repository.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val prefs = Preferences(InstrumentationRegistry.getInstrumentation().targetContext)
        val savedRecent = runBlocking { prefs.text("recent_live").first() }
        val source = "q7-guide-${System.nanoTime()}"
        val rows = List(6) { index ->
            val title = "Q7 %02d %s".format(index, if (index % 2 == 0) "Keep" else "Drop")
            Item("$source-$index", source, title, if (index < 4) "News" else "Sports",
                "LIVE", "", "", title.lowercase(), 1, "")
        }
        try {
            runBlocking {
                repo.library.save(Source(source, source, "", false, System.currentTimeMillis(), rows.size))
                repo.library.save(rows)
                prepareTestCatalog(repo, source)
                listOf(0, 2, 4).forEach { repo.updateMark(rows[it].id) { mark -> mark.copy(favorite = true, listed = true) } }
                prefs.set("recent_live", listOf(4, 0, 2).joinToString("\n") { rows[it].id })
            }
            val model = screen.runOnUiThread { ViewModelProvider(screen.activity)[LibraryModel::class.java] }
            val scopes = listOf(
                Q7LiveScope.list(source, category = "News") to listOf(0, 1, 2, 3),
                Q7LiveScope.list(source, query = "keep") to listOf(0, 2, 4),
                Q7LiveScope.list(source, shelf = "favorite") to listOf(0, 2, 4),
                Q7LiveScope.list(source, shelf = "list") to listOf(0, 2, 4),
                Q7LiveScope.list(source, shelf = "recent") to listOf(4, 0, 2),
                Q7LiveScope.list(source, shelf = "hub_recent") to listOf(4, 0, 2),
                Q7LiveScope.list(source) to rows.indices.toList(),
                Q7LiveScope.single(source) to listOf(0, 1, 2, 3),
            )
            for ((requestScope, indices) in scopes) {
                val expected = indices.map { rows[it] }
                val playing = expected[1]
                val request = LiveChannelGroup(listOf(playing), requestScope)
                val scope = q7PlaybackScope(playing, request)
                runBlocking {
                    rows.forEach { assertEquals(it.id in expected.map { row -> row.id }, q7ScopeContains(model, scope, it.id)) }
                }
                // Verify the full count/order and retained window, then the actual overlay contract.
                var pages: WindowPages? = null
                screen.runOnUiThread {
                    screen.activity.setContent {
                        val state = rememberQ7LiveScopePages(model, scope, playing.id)
                        SideEffect { pages = state }
                    }
                }
                screen.waitUntil(10_000) { screen.runOnUiThread { pages?.countLoaded == true } }
                screen.runOnIdle {
                    assertEquals(expected.size, pages?.count)
                    assertEquals(expected.map { it.id }, checkNotNull(pages).loaded().map { it.id })
                    assertTrue(checkNotNull(pages).pages.size <= 5)
                }
                var picked: Pair<Item, List<Item>>? = null
                screen.runOnUiThread {
                    screen.activity.setContent {
                        LumenaraTheme {
                            val state = remember { FullscreenState().apply { openGuide() } }
                            Box(Modifier.fillMaxSize()) {
                                FullscreenOverlay(model, playing, request, state,
                                    { item, group -> picked = item to group }, {}, 0, 0, null)
                            }
                        }
                    }
                }
                screen.wp21AwaitNode(hasTestTag("live-channel-${playing.id}") and isFocused())
                screen.onNodeWithTag("mini-guide-scope").assertTextEquals(scope.title)
                screen.onNodeWithContentDescription("Önceki kategori").assertDoesNotExist()
                screen.onNodeWithContentDescription("Sonraki kategori").assertDoesNotExist()
                expected.forEach { screen.onNodeWithTag("live-channel-${it.id}").assertExists() }
                rows.filter { it !in expected }.forEach {
                    screen.onNodeWithTag("live-channel-${it.id}").assertDoesNotExist()
                }
                screen.ok()
                screen.runOnIdle {
                    val selected = checkNotNull(picked)
                    assertEquals(playing.id, selected.first.id)
                    assertEquals(scope, (selected.second as LiveChannelGroup).scope)
                }
                val neighbor = runBlocking {
                    liveNeighbor(model, playing, checkNotNull(picked).second as LiveChannelGroup, 1)
                }
                assertEquals(expected[2].id, neighbor?.first?.id)
                assertEquals(scope, (neighbor?.second as LiveChannelGroup).scope)
            }
            // Standalone library/LiveComfort requests use the channel category, never all channels.
            val standalone = LiveChannelGroup(listOf(rows[0]), source)
            assertEquals("News", q7PlaybackScope(rows[0], standalone).title)
            assertEquals(rows[1].id, runBlocking { liveNeighbor(model, rows[0], standalone, 1) }?.first?.id)
        } finally {
            screen.runOnUiThread { screen.activity.setContent {} }
            runBlocking { prefs.set("recent_live", savedRecent); repo.remove(source) }
        }
    }

    @Test fun browsingNumberUsesOwnCategoryAndUncategorizedNumberUsesAllChannels() {
        val repo = Repository.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val source = "q7-number-${System.nanoTime()}"
        val rows = List(3) { i -> Item("$source-$i", source, "Q7 Number $i", if (i < 2) "News" else "",
            "LIVE", "", "", "q7 number $i", 1, "") }
        try {
            runBlocking {
                repo.library.save(Source(source, source, "", false, System.currentTimeMillis(), rows.size))
                repo.library.save(rows)
                prepareTestCatalog(repo, source)
            }
            val model = screen.runOnUiThread { ViewModelProvider(screen.activity)[LibraryModel::class.java] }
            for (number in listOf(1, 3)) {
                var control: LiveNumberControl? = null
                var picked: Pair<Item, List<Item>>? = null
                screen.runOnUiThread {
                    screen.activity.setContent {
                        val numbers = rememberLiveNumberControl(model, source, select = { item, group -> picked = item to group })
                        SideEffect { control = numbers }
                    }
                }
                screen.runOnIdle { checkNotNull(control).selectNumber(number) }
                screen.waitUntil(10_000) { screen.runOnUiThread { picked != null } }
                val selected = screen.runOnUiThread { checkNotNull(picked) }
                val group = selected.second as LiveChannelGroup
                val expectedScope = Q7LiveScope.ownCategory(selected.first)
                assertEquals(expectedScope, group.scope)
                screen.runOnUiThread {
                    screen.activity.setContent {
                        LumenaraTheme {
                            val state = remember { FullscreenState().apply { openGuide() } }
                            Box(Modifier.fillMaxSize()) {
                                FullscreenOverlay(model, selected.first, group, state, { _, _ -> }, {}, 0, 0, null)
                            }
                        }
                    }
                }
                screen.wp21AwaitNode(hasTestTag("live-channel-${selected.first.id}") and isFocused())
                screen.onNodeWithTag("mini-guide-scope").assertTextEquals(expectedScope.title)
                if (number == 1) {
                    screen.onNodeWithTag("live-channel-${rows[2].id}").assertDoesNotExist()
                    assertEquals(rows[1].id, runBlocking { liveNeighbor(model, selected.first, group, 1) }?.first?.id)
                } else {
                    rows.forEach { screen.onNodeWithTag("live-channel-${it.id}").assertExists() }
                    assertEquals(rows[1].id, runBlocking { liveNeighbor(model, selected.first, group, -1) }?.first?.id)
                }
            }
        } finally {
            screen.runOnUiThread { screen.activity.setContent {} }
            runBlocking { repo.remove(source) }
        }
    }

    @Test fun hubRecentRowConstructsARecencyScope() {
        val repo = Repository.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val prefs = Preferences(InstrumentationRegistry.getInstrumentation().targetContext)
        val savedRecent = runBlocking { prefs.text("recent_live").first() }
        val source = "q7-hub-${System.nanoTime()}"
        val rows = List(2) { i -> Item("$source-$i", source, "Q7 Hub $i", "News", "LIVE", "", "", "q7 hub $i", 1, "") }
        try {
            runBlocking {
                repo.library.save(Source(source, source, "", false, System.currentTimeMillis(), rows.size))
                repo.library.save(rows)
                prepareTestCatalog(repo, source)
                prefs.set("recent_live", rows.reversed().joinToString("\n") { it.id })
            }
            var picked: List<Item>? = null
            screen.runOnUiThread {
                val model = ViewModelProvider(screen.activity)[LibraryModel::class.java]
                screen.activity.setContent {
                    LumenaraTheme { Home(model, source, {}, { _, group -> picked = group }) {} }
                }
            }
            val card = hasContentDescription(rows[1].title) and hasAnyAncestor(hasTestTag("channel-shelf-Son kanal"))
            screen.wp21ScrollTo("hub", card)
            screen.wp21Focus(card)
            screen.ok()
            screen.runOnIdle {
                val group = checkNotNull(picked) as LiveChannelGroup
                assertEquals(Q7LiveScope.list(source, shelf = "hub_recent"), group.scope)
                assertEquals(rows.reversed().map { it.id }, group.map { it.id })
            }
        } finally {
            screen.runOnUiThread { screen.activity.setContent {} }
            runBlocking { prefs.set("recent_live", savedRecent); repo.remove(source) }
        }
    }
}
