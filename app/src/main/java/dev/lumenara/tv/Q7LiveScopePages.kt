package dev.lumenara.tv

import androidx.compose.runtime.*
import dev.lumenara.data.Item
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*

/** Recent shelves have their own bounded recency order; live SQL only supports favorite. */
internal fun q7ShelfIds(model: LibraryModel, scope: Q7LiveScope): Flow<List<String>> =
    if (scope.shelf == "program_search") model.repo.searchPrograms(scope.source, scope.query,
        wallClockTicks(30_000).map { at -> (at - 7 * 86_400_000L) to at })
        .map { hits -> hits.map { it.itemId }.distinct() }
    else if (scope.shelf == "airing") model.repo.nowAiring(scope.source, wallClockTicks(30_000), scope.query)
        .map { hits -> hits.map { it.itemId }.distinct() }
    else model.repo.recentLive(scope.source).map { rows ->
        rows.filter { (scope.category.isEmpty() || it.category == scope.category) &&
            it.search.contains(scope.query) }.map { it.id }
    }

internal suspend fun q7ScopeContains(model: LibraryModel, scope: Q7LiveScope, id: String): Boolean =
    if (scope.usesIds) id in q7ShelfIds(model, scope).first()
    else if (scope.usesCatalog) model.repo.browseIndex(scope.source, "LIVE", scope.category, scope.query, scope.shelf, id) != null
    else model.repo.liveIndex(scope.source, id, scope.category, scope.query, scope.shelf) != null

private suspend fun q7OrderedRows(model: LibraryModel, scope: Q7LiveScope, ids: List<String>): List<Item> {
    if (ids.isEmpty()) return emptyList()
    val byId = model.repo.liveByIds(scope.source, ids).first().associateBy { it.id }
    return ids.mapNotNull { byId[it] }
}

internal suspend fun q7ShelfNeighbor(model: LibraryModel, item: Item, scope: Q7LiveScope,
    delta: Int): Pair<Item, List<Item>>? {
    val ids = q7ShelfIds(model, scope).first()
    val index = ids.indexOf(item.id).takeIf { it >= 0 } ?: return null
    val targetIndex = (index + delta).coerceIn(0, ids.lastIndex)
    if (index == targetIndex) return null
    val rows = q7OrderedRows(model, scope, listOf(ids[targetIndex]))
    return rows.firstOrNull()?.let { it to LiveChannelGroup(rows, scope) }
}

internal suspend fun q7CatalogNeighbor(model: LibraryModel, item: Item, scope: Q7LiveScope,
    delta: Int): Pair<Item, List<Item>>? {
    val index = model.repo.browseIndex(scope.source, "LIVE", scope.category, scope.query, scope.shelf, item.id) ?: return null
    val count = model.repo.browseCount(scope.source, "LIVE", scope.category, scope.query, scope.shelf).first()
    if (count == 0) return null
    val targetIndex = (index + delta).coerceIn(0, count - 1)
    if (index == targetIndex) return null
    val rows = model.repo.browsePage(scope.source, "LIVE", scope.category, scope.query, scope.shelf, 1, targetIndex).first()
    return rows.firstOrNull()?.let { it to LiveChannelGroup(rows, scope) }
}

/** Uses the existing five-page driver; only small recency lists or skinny programme IDs are retained. */
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun rememberQ7LiveScopePages(model: LibraryModel, scope: Q7LiveScope, returnId: String): WindowPages {
    if (scope.usesCatalog) return rememberCatalogPages(model, scope.source, "LIVE", scope.category, scope.query, scope.shelf,
        pageSize = LIVE_PAGE_SIZE, columns = LIVE_GRID_COLUMNS, returnId = returnId)
    if (!scope.usesIds) return rememberLivePages(model, scope.source, scope.category, scope.query, scope.shelf, returnId)
    val hidden by remember(model.repo) { model.repo.hidden }
        .collectAsState(initial = null, context = Dispatchers.Main.immediate)
    val ids by remember(model, scope) { q7ShelfIds(model, scope) }
        .collectAsLoadingState()
    val state = remember(scope, hidden) { WindowPages(LIVE_PAGE_SIZE, LIVE_GRID_COLUMNS) }
    val currentIds by rememberUpdatedState(ids.orEmpty())
    if (hidden != null && ids != null) rememberWindowPagesDriver(state,
        page = { first, last -> snapshotFlow { currentIds }.flatMapLatest { all ->
            val selected = all.drop(first * LIVE_PAGE_SIZE).take((last - first + 1) * LIVE_PAGE_SIZE)
            if (selected.isEmpty()) flowOf(emptyList()) else model.repo.liveByIds(scope.source, selected).map { rows ->
                val byId = rows.associateBy { it.id }
                selected.mapNotNull { byId[it] }
            }
        } },
        total = { snapshotFlow { currentIds.size } },
        index = { currentIds.indexOf(returnId).coerceAtLeast(0) })
    return state
}
