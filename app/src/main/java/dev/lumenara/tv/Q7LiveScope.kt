package dev.lumenara.tv

import dev.lumenara.data.Item

/** A standalone launch is deliberately distinct from opening the all-channels list. */
internal enum class Q7LiveScopeKind { SINGLE, ALL, CATEGORY, SEARCH, SHELF }

internal data class Q7LiveScope(
    val kind: Q7LiveScopeKind,
    val source: String,
    val category: String = "",
    val query: String = "",
    val shelf: String = "",
    val searchTitle: String = query,
) {
    val title: String get() = when (kind) {
        Q7LiveScopeKind.SEARCH -> "Arama: $searchTitle"
        Q7LiveScopeKind.SHELF -> when (shelf) {
            "favorite" -> "Favoriler"
            "list" -> "İzleme listem"
            "recent" -> "Son izlenenler"
            "hub_recent" -> "Son kanal"
            "airing" -> "Şu an yayında"
            else -> shelf
        }
        else -> category.ifEmpty { "Tüm kanallar" }
    }
    val usesCatalog: Boolean get() = shelf == "list"
    val usesIds: Boolean get() = shelf in listOf("recent", "hub_recent", "airing", "program_search")

    companion object {
        /** Called by list producers, including an explicitly opened unfiltered list. */
        fun list(source: String, category: String = "", query: String = "", shelf: String = "",
            searchTitle: String = query) = Q7LiveScope(when {
                query.isNotEmpty() -> Q7LiveScopeKind.SEARCH
                shelf.isNotEmpty() -> Q7LiveScopeKind.SHELF
                category.isNotEmpty() -> Q7LiveScopeKind.CATEGORY
                else -> Q7LiveScopeKind.ALL
            }, source, category, query, shelf, searchTitle)

        fun single(source: String) = Q7LiveScope(Q7LiveScopeKind.SINGLE, source)
        fun ownCategory(item: Item) = list(item.source, category = item.category)
    }
}

internal fun q7PlaybackScope(item: Item, group: List<Item>?): Q7LiveScope {
    val scope = (group as? LiveChannelGroup)?.scope
    return if (scope == null || scope.kind == Q7LiveScopeKind.SINGLE) Q7LiveScope.ownCategory(item) else scope
}

/** Membership is supplied by the full repository scope, never by the retained page rows. */
internal suspend fun q7ResolveNumberScope(target: Item, current: Q7LiveScope?,
    contains: suspend (Q7LiveScope, String) -> Boolean): Q7LiveScope =
    if (current != null && contains(current, target.id)) current else Q7LiveScope.ownCategory(target)
