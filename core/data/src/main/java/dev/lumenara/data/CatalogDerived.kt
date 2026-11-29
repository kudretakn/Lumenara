package dev.lumenara.data

import androidx.room.*
import dev.lumenara.catalog.displayTitle
import dev.lumenara.catalog.isAdultCategory
import dev.lumenara.catalog.searchable
import dev.lumenara.catalog.categorySortKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.ensureActive

@Entity(tableName = "catalog_derived_state", primaryKeys = ["catalogGeneration", "source"])
data class CatalogDerivedState(val source: String, val phase: String = "derive",
    val cursor: String = "", val title: String = "", val number: Int = 0, val safeNumber: Int = 0,
    @ColumnInfo(defaultValue = "0") val catalogGeneration: Long = 0)

@Entity(tableName = "category_counts", primaryKeys = ["catalogGeneration", "source", "kind", "category"])
data class CategoryCount(val source: String, val kind: String, val category: String, val count: Int,
    val isAdult: Boolean, val sortOrder: String = "", val searchKey: String = "",
    @ColumnInfo(defaultValue = "0") val catalogGeneration: Long = 0)

@Entity(tableName = "catalog_stats", primaryKeys = ["catalogGeneration", "source", "kind", "showAdult"])
data class CatalogStat(val source: String, val kind: String, val showAdult: Boolean, val count: Int,
    @ColumnInfo(defaultValue = "0") val catalogGeneration: Long = 0)

data class DerivedAssignment(val id: String, val cleanTitle: String, val sortKey: String, val isAdult: Boolean, val catalogGeneration: Long = 0)
data class ChannelAssignment(val id: String, val channelNumber: Int, val safeChannelNumber: Int, val catalogGeneration: Long = 0)
data class DerivedTitleCandidate(val id: String, val title: String, val displayTitle: String, val category: String)
data class NumberCandidate(val id: String, val sortKey: String, val isAdult: Boolean)
data class StoredChannelNumber(val id: String, val channelNumber: Int, val safeChannelNumber: Int)
data class DerivedCandidate(val id: String, val source: String, val kind: String, val title: String,
    val displayTitle: String, val category: String, val isAdult: Boolean,
    val categoryWinner: Boolean, val winner: Boolean, val safeWinner: Boolean)

@Dao
interface CatalogDerivedDao : Wp23GenerationDao {
    // An unfinished DDL-only upgrade is loading, not an empty catalog. This probe
    // stays on sources/state; startup must never scan items to decide readiness.
    @Query("""SELECT NOT EXISTS(SELECT 1 FROM sources s
        LEFT JOIN wp23_active_derived d ON d.source=s.id
        WHERE (:source='' OR s.id=:source) AND (d.source IS NULL OR d.phase!='done'))""")
    fun ready(source: String): Flow<Boolean>

    // Sources/state only: a completed catalog never gets rechecked by scanning items.
    @Query("""SELECT s.id FROM sources s LEFT JOIN wp23_active_derived d ON d.source=s.id
        WHERE d.source IS NULL OR d.phase!='done' ORDER BY s.id LIMIT 1""")
    suspend fun pendingSource(): String?
    @Query("SELECT * FROM wp23_active_derived WHERE source=:source")
    suspend fun state(source: String): CatalogDerivedState?
    @Upsert suspend fun wp23Save(state: CatalogDerivedState)
    suspend fun save(state: CatalogDerivedState) = wp23Save(state.copy(catalogGeneration = wp23Head(state.source)))
    @Upsert suspend fun wp23SaveCategories(rows: List<CategoryCount>)
    suspend fun save(rows: List<CategoryCount>) = wp23SaveCategories(rows.map { it.copy(catalogGeneration = wp23Head(it.source)) })
    @Upsert suspend fun wp23SaveStats(rows: List<CatalogStat>)
    suspend fun stats(rows: List<CatalogStat>) = wp23SaveStats(rows.map { it.copy(catalogGeneration = wp23Head(it.source)) })
    @androidx.room.Update(entity = Item::class) suspend fun wp23Rawderive(rows: List<DerivedAssignment>)
    @Transaction suspend fun derive(rows: List<DerivedAssignment>) {
        wp23Rawderive(rows.map { it.copy(catalogGeneration = wp23GenerationForId(it.id)) })
    }
    @androidx.room.Update(entity = Item::class) suspend fun wp23Rawchannels(rows: List<ChannelAssignment>)
    @Transaction suspend fun channels(rows: List<ChannelAssignment>) {
        wp23Rawchannels(rows.map { it.copy(catalogGeneration = wp23GenerationForId(it.id)) })
    }
    @Query("DELETE FROM category_counts WHERE catalogGeneration=COALESCE((SELECT generation FROM catalog_heads WHERE source=category_counts.source),0) AND source=:source") suspend fun clearCategories(source: String)
    @Query("DELETE FROM catalog_stats WHERE catalogGeneration=COALESCE((SELECT generation FROM catalog_heads WHERE source=catalog_stats.source),0) AND source=:source") suspend fun clearStats(source: String)
    @Query("SELECT * FROM wp23_active_categories WHERE source=:source") suspend fun categories(source: String): List<CategoryCount>
    @Query("SELECT * FROM wp23_active_stats WHERE source=:source") suspend fun stats(source: String): List<CatalogStat>
    @Query("SELECT * FROM wp23_active_categories WHERE source=:source AND kind=:kind AND category=:category")
    suspend fun category(source: String, kind: String, category: String): CategoryCount?
    @Query("SELECT * FROM wp23_active_stats WHERE source=:source AND kind=:kind AND showAdult=:show")
    suspend fun stat(source: String, kind: String, show: Boolean): CatalogStat?
    @Query("DELETE FROM catalog_stats WHERE catalogGeneration=COALESCE((SELECT generation FROM catalog_heads WHERE source=catalog_stats.source),0) AND source=:source AND kind=:kind AND showAdult=:show")
    suspend fun deleteStat(source: String, kind: String, show: Boolean)
    @Query("DELETE FROM category_counts WHERE catalogGeneration=COALESCE((SELECT generation FROM catalog_heads WHERE source=category_counts.source),0) AND source=:source AND kind=:kind AND category=:category")
    suspend fun deleteCategory(source: String, kind: String, category: String)
    @Query("""SELECT COUNT(*) FROM wp23_active_items i WHERE i.source=:source AND i.kind=:kind AND i.category=:category
        AND (i.versionKey='' OR NOT EXISTS(SELECT 1 FROM wp23_active_items v WHERE v.versionKey=i.versionKey
            AND v.category=i.category AND v.versionRank<i.versionRank))""")
    suspend fun categorySize(source: String, kind: String, category: String): Int
    @Query("""SELECT COUNT(*) FROM wp23_active_items i WHERE i.source=:source AND i.kind=:kind AND
        ((:show=1 AND (i.versionKey='' OR i.isRepresentative=1)) OR
        (:show=0 AND i.isAdult=0 AND (i.versionKey='' OR NOT EXISTS(SELECT 1 FROM wp23_active_items v
            WHERE v.versionKey=i.versionKey AND v.isAdult=0 AND v.versionRank<i.versionRank))))""")
    suspend fun statSize(source: String, kind: String, show: Boolean): Int
    @Query("""SELECT kind,SUM(count) AS count FROM wp23_active_stats WHERE showAdult=:showAdult
        AND (:source='' OR source=:source) GROUP BY kind ORDER BY kind""")
    fun totals(source: String, showAdult: Boolean): Flow<List<HubTotal>>
    @Query("""SELECT id,title,displayTitle,category FROM wp23_active_items WHERE source=:source AND id>:cursor ORDER BY id LIMIT :limit""")
    suspend fun rows(source: String, cursor: String, limit: Int): List<DerivedTitleCandidate>
    @Query("""SELECT id,sortKey,isAdult FROM wp23_active_items
        WHERE source=:source AND kind='LIVE' AND (sortKey,id)>(:title,:id)
        ORDER BY sortKey,id LIMIT :limit""")
    suspend fun channels(source: String, title: String, id: String, limit: Int): List<NumberCandidate>
    @Query("""SELECT i.id,i.source,i.kind,i.title,i.displayTitle,i.category,i.isAdult,
        (i.versionKey='' OR NOT EXISTS(SELECT 1 FROM wp23_active_items v WHERE v.versionKey=i.versionKey
            AND v.category=i.category AND v.versionRank<i.versionRank)) AS categoryWinner,
        (i.versionKey='' OR i.isRepresentative=1) AS winner,
        (i.isAdult=0 AND (i.versionKey='' OR NOT EXISTS(SELECT 1 FROM wp23_active_items v
            WHERE v.versionKey=i.versionKey AND v.isAdult=0 AND v.versionRank<i.versionRank))) AS safeWinner
        FROM wp23_active_items i WHERE i.source=:source AND i.id>:cursor ORDER BY i.id LIMIT :limit""")
    suspend fun counts(source: String, cursor: String, limit: Int): List<DerivedCandidate>
    @Query("SELECT id,channelNumber,safeChannelNumber FROM wp23_active_items WHERE id IN (:ids) AND kind='LIVE' AND (:source='' OR source=:source)")
    suspend fun numbered(source: String, ids: List<String>): List<StoredChannelNumber>
    @Query("SELECT * FROM wp23_active_items WHERE source=:source AND channelNumber=:number AND kind='LIVE' LIMIT 1")
    suspend fun channel(source: String, number: Int): Item?
    @Query("SELECT * FROM wp23_active_items WHERE source=:source AND safeChannelNumber=:number AND kind='LIVE' LIMIT 1")
    suspend fun safeChannel(source: String, number: Int): Item?

}

data class HubTotal(val kind: String, val count: Int)

/** Source-local, resumable work. Cursor and output commit together; never invoked on DB open.
 * Refresh calls this before publishing; pending upgrades resume immediately on IO.
 */
class CatalogDerivedBackfill(private val db: LibraryDb) {
    private val dao = db.derived()
    suspend fun reset(source: String) = db.withTransaction {
        dao.clearCategories(source)
        dao.clearStats(source)
        dao.save(CatalogDerivedState(source))
    }
    /** Recount only categories whose membership or representative may have changed. */
    suspend fun refreshCategories(source: String, keys: Set<Pair<String, String>>) {
        for ((kind, category) in keys) {
            val count = dao.categorySize(source, kind, category)
            val old = dao.category(source, kind, category)
            if (count == 0) {
                if (old != null) dao.deleteCategory(source, kind, category)
            } else {
                val next = CategoryCount(source, kind, category, count, isAdultCategory(category),
                    categorySortKey(category), searchable(category))
                if (old != next) dao.save(listOf(next))
            }
        }
        for (kind in keys.map { it.first }.distinct()) for (show in listOf(false, true)) {
            val next = CatalogStat(source, kind, show, dao.statSize(source, kind, show))
            val old = dao.stat(source, kind, show)
            if (next.count == 0) {
                if (old != null) dao.deleteStat(source, kind, show)
            } else if (old != next) dao.stats(listOf(next))
        }
    }

    suspend fun refreshChannels(source: String) {
        var title = ""
        var id = ""
        var number = 0
        var safe = 0
        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val rows = dao.channels(source, title, id, 250)
            if (rows.isEmpty()) break
            dao.channels(rows.map { ChannelAssignment(it.id, ++number, if (it.isAdult) 0 else ++safe) })
            title = rows.last().sortKey
            id = rows.last().id
        }
    }

    suspend fun runBatch(source: String, limit: Int = 250): Boolean {
        require(limit in 1..500)
        val start = android.os.SystemClock.elapsedRealtime()
        var phase = "done"
        val more = db.withTransaction {
            val state = dao.state(source) ?: CatalogDerivedState(source)
            phase = state.phase
            var next = state
            when (state.phase) {
                "reset" -> {
                    dao.clearCategories(source)
                    dao.clearStats(source)
                    next = CatalogDerivedState(source)
                }
                "derive" -> {
                    val rows = dao.rows(source, state.cursor, limit)
                    dao.derive(rows.map { row ->
                        val clean = row.displayTitle.ifEmpty { row.title }.displayTitle()
                        DerivedAssignment(row.id, clean, searchable(clean), isAdultCategory(row.category))
                    })
                    next = if (rows.isEmpty()) state.copy(phase = "counts", cursor = "")
                        else state.copy(cursor = rows.last().id)
                }
                "counts" -> {
                    val rows = dao.counts(source, state.cursor, limit)
                    val categories = mutableMapOf<Pair<String, String>, CategoryCount>()
                    val stats = mutableMapOf<Pair<String, Boolean>, CatalogStat>()
                    rows.filter { it.kind in listOf("LIVE", "MOVIE", "SERIES") }.forEach { row ->
                        if (row.categoryWinner) {
                            val key = row.kind to row.category
                            val old = categories[key] ?: dao.category(source, row.kind, row.category)
                                ?: CategoryCount(source, row.kind, row.category, 0, row.isAdult,
                                    sortOrder = categorySortKey(row.category), searchKey = searchable(row.category))
                            categories[key] = old.copy(count = old.count + 1)
                        }
                        for ((show, winner) in listOf(true to row.winner, false to row.safeWinner)) if (winner) {
                            val key = row.kind to show
                            val old = stats[key] ?: dao.stat(source, row.kind, show) ?: CatalogStat(source, row.kind, show, 0)
                            stats[key] = old.copy(count = old.count + 1)
                        }
                    }
                    dao.save(categories.values.toList())
                    dao.stats(stats.values.toList())
                    next = if (rows.isEmpty()) {
                        state.copy(phase = "channels", cursor = "")
                    } else state.copy(cursor = rows.last().id)
                }
                "channels" -> {
                    val rows = dao.channels(source, state.title, state.cursor, limit)
                    var number = state.number
                    var safe = state.safeNumber
                    dao.channels(rows.map { ChannelAssignment(it.id, ++number, if (it.isAdult) 0 else ++safe) })
                    next = if (rows.isEmpty()) state.copy(phase = "done") else state.copy(
                        cursor = rows.last().id, title = rows.last().sortKey, number = number, safeNumber = safe)
                }
                "done" -> return@withTransaction false
                else -> error("Unknown catalog backfill phase")
            }
            dao.save(next)
            next.phase != "done"
        }
        when (phase) {
            "derive" -> StartupPerf.elapsed("catalog_titles_batch", start)
            "counts" -> StartupPerf.elapsed("catalog_counts_batch", start)
            "channels" -> StartupPerf.elapsed("catalog_channel_numbers_batch", start)
        }
        StartupPerf.elapsed("catalog_derived_batch", start)
        if (!more) StartupPerf.elapsed("catalog_derived_done", start)
        return more
    }
}
