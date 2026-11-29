package dev.lumenara.tv

import dev.lumenara.data.Item
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Q7LiveScopeTest {
    private fun channel(id: String = "playing", category: String = "News") =
        Item(id, "source", id, category, "LIVE", "", "", id, 1, "")

    @Test fun standaloneAndExplicitAllChannelsRemainDistinct() {
        val item = channel()
        val standalone = LiveChannelGroup(listOf(item), item.source)
        val all = LiveChannelGroup(listOf(item), item.source, "", "", "")
        assertEquals(Q7LiveScopeKind.SINGLE, standalone.scope.kind)
        assertEquals(Q7LiveScopeKind.ALL, all.scope.kind)
        assertEquals("News", q7PlaybackScope(item, standalone).title)
        assertEquals("News", q7PlaybackScope(item, emptyList()).title)
        assertEquals("Tüm kanallar", q7PlaybackScope(item, all).title)
        assertEquals("Tüm kanallar", q7PlaybackScope(channel(category = ""), null).title)
    }

    @Test fun titlesDescribeEveryListKindWithoutCategoryNavigation() {
        assertEquals("News", Q7LiveScope.list("source", category = "News").title)
        assertEquals("Arama: İyi Haber", Q7LiveScope.list("source", query = "iyi haber", searchTitle = "İyi Haber").title)
        assertEquals("Arama: film", Q7LiveScope.list("source", query = "film", shelf = "program_search").title)
        assertEquals("İzleme listem", Q7LiveScope.list("source", shelf = "list").title)
        assertEquals("Favoriler", Q7LiveScope.list("source", shelf = "favorite").title)
        assertEquals("Son izlenenler", Q7LiveScope.list("source", shelf = "recent").title)
        assertEquals("Son kanal", Q7LiveScope.list("", shelf = "hub_recent").title)
        assertEquals("Şu an yayında", Q7LiveScope.list("source", shelf = "airing").title)
    }

    @Test fun numberInsideListPreservesEveryFilter() = runBlocking {
        val scope = Q7LiveScope.list("", "News", "keep", "favorite")
        val resolved = q7ResolveNumberScope(channel("member"), scope) { actual, id ->
            assertSame(scope, actual)
            assertEquals("member", id)
            true
        }
        assertSame(scope, resolved)
    }

    @Test fun numberBeyondLoadedWindowUsesFullMembership() = runBlocking {
        val playing = channel()
        val scope = Q7LiveScope.list("source", query = "keep")
        val loaded = LiveChannelGroup(listOf(playing), scope)
        val distant = channel("distant")
        assertFalse(loaded.any { it.id == distant.id })
        var queried = false
        val resolved = q7ResolveNumberScope(distant, q7PlaybackScope(playing, loaded)) { actual, id ->
            queried = true
            actual == scope && id == "distant"
        }
        assertTrue(queried)
        assertSame(scope, resolved)
    }

    @Test fun numberOutsideListFallsBackToOwnCategoryOrAll() = runBlocking {
        val scope = Q7LiveScope.list("source", shelf = "favorite")
        assertEquals(Q7LiveScope.list("source", category = "Sports"),
            q7ResolveNumberScope(channel(category = "Sports"), scope) { _, _ -> false })
        assertEquals(Q7LiveScope.list("source"),
            q7ResolveNumberScope(channel(category = ""), scope) { _, _ -> false })
    }

    @Test fun numberInExplicitAllChannelsDoesNotFallBackToTargetCategory() = runBlocking {
        val all = Q7LiveScope.list("source")
        val resolved = q7ResolveNumberScope(channel(category = "Sports"), all) { _, _ -> true }
        assertSame(all, resolved)
        assertEquals(Q7LiveScopeKind.ALL, resolved.kind)
    }

    @Test fun browsingNumberDoesNotAcquireAnUnrelatedList() = runBlocking {
        val resolved = q7ResolveNumberScope(channel(), null) { _, _ -> error("No playback list") }
        assertEquals(Q7LiveScopeKind.CATEGORY, resolved.kind)
        assertEquals("News", resolved.category)
    }

    @Test fun guideAndNeighborWindowCanChangeWithoutChangingScope() {
        val scope = Q7LiveScope.list("", "News", "keep", "favorite")
        val selected = channel("selected")
        val replacement = LiveChannelGroup(listOf(selected), scope)
        assertSame(scope, q7PlaybackScope(selected, replacement))
    }
}
