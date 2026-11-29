package dev.lumenara.data

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.util.UUID

/** User state owns this identity, never a disposable catalog row. */
@Entity(tableName = "content_identity", indices = [Index("source")])
data class Wp23ContentIdentity(@PrimaryKey val id: String, val source: String)

@Entity(tableName = "catalog_heads", foreignKeys = [ForeignKey(entity = Source::class,
    parentColumns = ["id"], childColumns = ["source"], onDelete = ForeignKey.CASCADE)])
data class Wp23CatalogHead(@PrimaryKey val source: String, val generation: Long)

/** Allocated before loading; ready means all content and derived rows are durable. */
@Entity(tableName = "catalog_generations", indices = [Index("source")])
data class Wp23GenerationState(@PrimaryKey val generation: Long, val source: String, val ready: Boolean = false, val published: Boolean = false)

const val WP23_ITEMS_VIEW = "SELECT i.*,i.catalogOrder AS rowid FROM items i JOIN sources s ON s.id=i.source WHERE i.catalogGeneration=COALESCE((SELECT h.generation FROM catalog_heads h WHERE h.source=i.source),0)"
const val WP23_CATEGORIES_VIEW = "SELECT i.* FROM category_counts i JOIN sources s ON s.id=i.source WHERE i.catalogGeneration=COALESCE((SELECT h.generation FROM catalog_heads h WHERE h.source=i.source),0)"
const val WP23_STATS_VIEW = "SELECT i.* FROM catalog_stats i JOIN sources s ON s.id=i.source WHERE i.catalogGeneration=COALESCE((SELECT h.generation FROM catalog_heads h WHERE h.source=i.source),0)"
const val WP23_DERIVED_VIEW = "SELECT i.* FROM catalog_derived_state i JOIN sources s ON s.id=i.source WHERE i.catalogGeneration=COALESCE((SELECT h.generation FROM catalog_heads h WHERE h.source=i.source),0)"

@DatabaseView(value = WP23_ITEMS_VIEW, viewName = "wp23_active_items")
data class Wp23ActiveItem(@Embedded val item: Item, val rowid: Long)
@DatabaseView(value = WP23_CATEGORIES_VIEW, viewName = "wp23_active_categories")
data class Wp23ActiveCategory(@Embedded val row: CategoryCount)
@DatabaseView(value = WP23_STATS_VIEW, viewName = "wp23_active_stats")
data class Wp23ActiveStat(@Embedded val row: CatalogStat)
@DatabaseView(value = WP23_DERIVED_VIEW, viewName = "wp23_active_derived")
data class Wp23ActiveDerived(@Embedded val row: CatalogDerivedState)

@Dao
interface Wp23GenerationDao {
    @Query("SELECT COALESCE((SELECT generation FROM catalog_heads WHERE source=:source),0)")
    fun wp23Head(source: String): Long
    @Query("SELECT COALESCE((SELECT h.generation FROM content_identity i JOIN catalog_heads h ON h.source=i.source WHERE i.id=:id),0)")
    fun wp23GenerationForId(id: String): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun wp23Identities(rows: List<Wp23ContentIdentity>)
    @Upsert fun wp23Head(row: Wp23CatalogHead)
    @Upsert fun wp23Generation(row: Wp23GenerationState)
    @Query("SELECT COALESCE(MAX(generation),0) FROM (SELECT generation FROM catalog_generations UNION ALL SELECT generation FROM catalog_heads)") fun wp23LastGeneration(): Long
    @Query("SELECT ready FROM catalog_generations WHERE generation=:generation AND source=:source")
    fun wp23Ready(source: String, generation: Long): Boolean?
    @Query("SELECT rowid FROM wp23_active_items WHERE id=:id") fun wp23StoredOrder(id: String): Long?
    // A generation reserves the parser's 300,000-row limit so new rows sort after
    // every earlier source, while copied logical IDs retain their original order.
    @Query("SELECT MAX(COALESCE((SELECT MAX(catalogOrder) FROM items),0),COALESCE((SELECT MAX(generation)*300001 FROM catalog_generations),0))+1")
    fun wp23NextOrder(): Long
    @Query("SELECT * FROM wp23_active_items WHERE source=:source AND rowid>:cursor ORDER BY rowid LIMIT 64")
    suspend fun wp23OrderedPage(source: String, cursor: Long): List<Wp23ActiveItem>
    @Query("DELETE FROM content_identity WHERE source=:id") fun wp23DeleteIdentitySource(id: String)
    @Query("DELETE FROM catalog_derived_state WHERE source=:id") fun wp23DeleteDerivedSource(id: String)
    @Query("DELETE FROM category_counts WHERE source=:id") fun wp23DeleteCategorySource(id: String)
    @Query("DELETE FROM catalog_stats WHERE source=:id") fun wp23DeleteStatSource(id: String)
}

/** Inert in production. The separate WP11 process parks here, then is killed by its parent. */
@VisibleForTesting
object Wp23GenerationProbe {
    @Volatile var observer: ((String) -> Unit)? = null
    fun hit(boundary: String) { observer?.invoke(boundary) }
}

/** Room runs migrations in a transaction. Re-entry after rollback starts at schema 16 again;
 * a second invocation on a completed schema is also safe. No foreign-key disabling is needed.
 */
internal fun wp23Migrate(db: SupportSQLiteDatabase) {
    val migrated = db.query("PRAGMA table_info(items)").use { rows ->
        var found = false
        while (rows.moveToNext()) if (rows.getString(1) == "catalogGeneration") found = true
        found
    }
    if (migrated) {
        db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) }
        return
    }
    val tables = listOf("items", "marks", "collections", "mappings", "item_redirects",
        "wp19_search_documents", "wp19_search_grams", "wp22_dirty",
        "category_counts", "catalog_stats", "catalog_derived_state")
    val definitions = tables.associateWith { table ->
        db.query("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use {
            check(it.moveToFirst()); it.getString(0)
        }
    }
    val indexes = tables.flatMap { table ->
        db.query("SELECT sql FROM sqlite_master WHERE type='index' AND tbl_name=? AND sql IS NOT NULL", arrayOf(table)).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0)) }
        }
    }
    db.execSQL("CREATE TABLE content_identity (id TEXT NOT NULL, source TEXT NOT NULL, PRIMARY KEY(id))")
    db.execSQL("CREATE INDEX index_content_identity_source ON content_identity(source)")
    db.execSQL("INSERT INTO content_identity SELECT id,source FROM items")
    db.execSQL("CREATE TABLE catalog_heads (source TEXT NOT NULL, generation INTEGER NOT NULL, PRIMARY KEY(source), FOREIGN KEY(source) REFERENCES sources(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
    db.execSQL("INSERT INTO catalog_heads SELECT id,0 FROM sources")
    db.execSQL("CREATE TABLE catalog_generations (generation INTEGER NOT NULL, source TEXT NOT NULL, ready INTEGER NOT NULL, published INTEGER NOT NULL, PRIMARY KEY(generation))")
    db.execSQL("CREATE INDEX index_catalog_generations_source ON catalog_generations(source)")
    // Disk copies, including all mark fields and legacy row ordering. Children are dropped
    // first so DROP TABLE cannot cascade into the copies or any surviving user relation.
    for (table in tables) db.execSQL("CREATE TABLE wp23_copy_$table AS SELECT ${if (table == "items") "rowid AS wp23_rowid," else ""}* FROM $table")
    for (table in listOf("wp19_search_grams", "wp19_search_documents", "wp22_dirty", "marks", "collections", "mappings", "item_redirects", "items", "category_counts", "catalog_stats", "catalog_derived_state")) db.execSQL("DROP TABLE $table")
    val scoped = setOf("items", "category_counts", "catalog_stats", "catalog_derived_state")
    for (table in tables) {
        var sql = definitions.getValue(table)
        if (table in scoped) {
            sql = sql.replace(Regex("PRIMARY KEY\\s*\\("), "catalogGeneration INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(catalogGeneration,")
            sql = sql.replace(Regex(",\\s*FOREIGN KEY\\s*\\(`?source`?\\) REFERENCES `?sources`?\\s*\\(`?id`?\\) ON UPDATE NO ACTION ON DELETE CASCADE"), "")
            if (table == "items") {
                sql = sql.replace("catalogGeneration INTEGER", "catalogOrder INTEGER NOT NULL DEFAULT 0, catalogGeneration INTEGER")
                sql = sql.dropLast(1) + ", FOREIGN KEY(id) REFERENCES content_identity(id) ON UPDATE NO ACTION ON DELETE CASCADE)"
            }
        } else sql = sql.replace(Regex("REFERENCES `?items`?\\s*\\("), "REFERENCES content_identity(")
        db.execSQL(sql)
        val columns = db.query("PRAGMA table_info(wp23_copy_$table)").use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(1)) }
        }
        val target = columns.joinToString(",") { if (it == "wp23_rowid") "rowid" else "`$it`" }
        db.execSQL("INSERT INTO $table ($target) SELECT ${columns.joinToString(",") { "`$it`" }} FROM wp23_copy_$table")
        if (table == "items") db.execSQL("UPDATE items SET catalogOrder=rowid")
        db.execSQL("DROP TABLE wp23_copy_$table")
    }
    for (sql in indexes) {
        if (sql.contains("index_wp19_search_documents_itemId"))
            db.execSQL("CREATE UNIQUE INDEX index_wp19_search_documents_itemId_search ON wp19_search_documents(itemId,search)")
        else db.execSQL(sql)
    }
    db.execSQL("CREATE INDEX index_items_id_catalogGeneration ON items(id,catalogGeneration)")
    db.execSQL("CREATE INDEX index_items_catalogOrder ON items(catalogOrder)")
    db.execSQL("CREATE INDEX index_items_source_catalogOrder ON items(source,catalogOrder)")
    for ((name, sql) in listOf("wp23_active_items" to WP23_ITEMS_VIEW, "wp23_active_categories" to WP23_CATEGORIES_VIEW,
        "wp23_active_stats" to WP23_STATS_VIEW, "wp23_active_derived" to WP23_DERIVED_VIEW)) db.execSQL("CREATE VIEW `$name` AS $sql")
    db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) { "WP23 migration foreign key failure" } }
}

/** One private Room file per source preparation, holding only the normal sealed locator fields.
 * Its long transactions cannot queue user writes on lumenara.db. No live settings are written here.
 */
@VisibleForTesting
class Wp23CatalogStage private constructor(
    private val directory: File,
    val database: LibraryDb,
    private val live: LibraryDb,
    val source: String,
    val generation: Long,
) : Closeable {
    private val dao get() = live.library()
    private var searchCovered = false
    private var computation: Wp22CatalogState? = null
    private var pendingInputs = false
    private var preparationClosed = false

    suspend fun load() {
        Wp23GenerationProbe.hit("generation-prepared")
        var cursor = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val ordered = database.library().wp23OrderedPage(source, cursor)
            if (ordered.isEmpty()) break
            val rows = ordered.map { it.item }
            live.withTransaction {
                dao.wp23Identities(rows.map { Wp23ContentIdentity(it.id, it.source) })
                dao.wp19WriteItems(rows.map { it.copy(catalogGeneration = generation) })
            }
            // Posting work has a separate, smaller transaction budget from content copies.
            for (batch in rows.chunked(8)) live.withTransaction {
                for (row in batch) wp23IndexRevision(live.openHelper.writableDatabase, row.id, row.search)
            }
            cursor = ordered.last().rowid
            Wp23GenerationProbe.hit("generation-loading")
        }
        wp23Copy(database, live, "category_counts", "source=?", arrayOf(source), generation)
        wp23Copy(database, live, "catalog_stats", "source=?", arrayOf(source), generation)
        wp23Copy(database, live, "catalog_derived_state", "source=?", arrayOf(source), generation)
        // This is a private computation cache, not visible catalog state. Invalidate its
        // completion flag BEFORE replacing it so a killed load can only request a recompute.
        live.withTransaction {
            live.openHelper.writableDatabase.execSQL("DELETE FROM wp22_catalog_state WHERE source=?", arrayOf(source))
        }
        wp23DeleteBatches(live, "wp22_dirty", "source=?", arrayOf(source))
        wp23DeleteBatches(live, "wp22_inputs", "source=?", arrayOf(source))
        // Unlike generation rows, this rebuildable cache still references sources.
        // A fresh add/restore deliberately has no live source until publication, so
        // its immediate FK cannot be satisfied here (nor by deferring this batch).
        pendingInputs = dao.source(source) == null
        if (!pendingInputs) {
            wp23Copy(database, live, "wp22_inputs", "source=?", arrayOf(source))
            computation = database.library().wp22State(source)
        }
        searchCovered = dao.wp19State()?.done == true || live.openHelper.readableDatabase.query(
            """SELECT NOT EXISTS(SELECT 1 FROM wp23_active_items i WHERE i.source!=? AND NOT EXISTS(
                SELECT 1 FROM wp19_search_documents d WHERE d.itemId=i.id AND d.search=i.search))""", arrayOf(source)).use {
            check(it.moveToFirst()); it.getInt(0) != 0
        }
        live.withTransaction { dao.wp23Generation(Wp23GenerationState(generation, source, ready = true)) }
        Wp23GenerationProbe.hit("generation-ready")
        // Keep a new source's private cache until the source itself commits.
        if (!pendingInputs) close()
    }

    /** Caller owns the small publication transaction (and, if needed, the settings journal). */
    suspend fun publish(row: Source, removedPlaylistEpisodes: Set<String> = emptySet()) {
        require(row.id == source)
        check(live.inTransaction())
        check(dao.wp23Ready(source, generation) == true)
        Wp23GenerationProbe.hit("generation-before-publish")
        dao.save(row)
        dao.wp23Generation(Wp23GenerationState(generation, source, ready = true, published = true))
        dao.wp23Head(Wp23CatalogHead(source, generation))
        Wp23GenerationProbe.hit("generation-pointer")
        // A complete M3U refresh explicitly deletes unmatched, removed episodes and their
        // user state (the pre-generation prunePlaylist contract). This is content deletion,
        // not old-generation collection: never delete an identity that is still active.
        // Keep deletion in the pointer transaction so rollback restores catalog AND state.
        for (ids in removedPlaylistEpisodes.chunked(64)) {
            live.openHelper.writableDatabase.execSQL("""DELETE FROM content_identity
                WHERE source=? AND id IN (${ids.joinToString(",") { "?" }})
                AND NOT EXISTS(SELECT 1 FROM wp23_active_items i WHERE i.id=content_identity.id)""",
                (listOf(source) + ids).toTypedArray())
        }
        computation?.let { dao.wp22SaveState(it) }
        // Coverage was checked before publication; no catalog-size probe under this writer.
        if (searchCovered && dao.wp19State()?.done != true) dao.wp19SaveState(Wp19SearchState(done = true))
    }

    /** Optional cache work, in bounded transactions AFTER the publication/journal commit.
     * No completion flag is written until every input is durable. Interruption or a cache
     * failure leaves the published catalog usable and requests a full computation next time.
     */
    suspend fun finish() {
        if (!pendingInputs) return
        check(!live.inTransaction())
        check(dao.source(source) != null && dao.wp23Head(source) == generation)
        try {
            wp23Copy(database, live, "wp22_inputs", "source=?", arrayOf(source))
            database.library().wp22State(source)?.let { state ->
                live.withTransaction { dao.wp22SaveState(state) }
            }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            // Cache availability must not turn an already committed restore into a failure.
        } finally {
            pendingInputs = false
            close()
        }
    }

    override fun close() {
        if (preparationClosed) return
        preparationClosed = true
        database.close()
        directory.deleteRecursively()
    }

    companion object {
        suspend fun create(context: Context, live: LibraryDb, source: Source): Wp23CatalogStage {
            val root = File(context.cacheDir, "wp23-catalog-stages")
            check(root.mkdirs() || root.isDirectory)
            val directory = File(root, UUID.randomUUID().toString()).also { check(it.mkdir()) }
            val stage = Room.databaseBuilder(context.applicationContext, LibraryDb::class.java,
                File(directory, "catalog.db").absolutePath).build()
            try {
                stage.library().save(source)
                // Preserve provider row order even when IDs are lexically unrelated to it.
                wp23Copy(live, stage, "content_identity", "source=?", arrayOf(source.id))
                wp23Copy(live, stage, "wp23_active_items", "source=? ORDER BY rowid", arrayOf(source.id), 0, "items")
                for (table in listOf("category_counts", "catalog_stats", "catalog_derived_state")) {
                    val view = when (table) { "category_counts" -> "wp23_active_categories"; "catalog_stats" -> "wp23_active_stats"; else -> "wp23_active_derived" }
                    wp23Copy(live, stage, view, "source=?", arrayOf(source.id), 0, table)
                }
                for (table in listOf("wp22_inputs", "wp22_catalog_state", "wp22_dirty", "version_backfill_rows"))
                    wp23Copy(live, stage, table, "source=?", arrayOf(source.id))
                wp23Copy(live, stage, "version_backfill_state", "1=1", emptyArray())
                val generation = live.withTransaction {
                    val next = maxOf(System.currentTimeMillis(), live.library().wp23LastGeneration() + 1)
                    live.library().wp23Generation(Wp23GenerationState(next, source.id))
                    next
                }
                stage.library().wp23Generation(Wp23GenerationState(generation, source.id))
                return Wp23CatalogStage(directory, stage, live, source.id, generation)
            } catch (failure: Throwable) {
                stage.close(); directory.deleteRecursively(); throw failure
            }
        }
    }
}

/** Internal table names only. Rows are bound, never interpolated; one cursor and <=64 rows. */
internal suspend fun wp23Copy(from: LibraryDb, to: LibraryDb, table: String, where: String,
    args: Array<out Any>, generation: Long? = null, target: String = table) {
    val targetDb = to.openHelper.writableDatabase
    val columns = targetDb.query("PRAGMA table_info($target)").use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getString(1)) }
    }
    val projection = columns.joinToString(",") { "`$it`" }
    val readProjection = columns.joinToString(",") {
        if (it == "catalogOrder" && table == "wp23_active_items") "rowid AS catalogOrder" else "`$it`"
    }
    from.openHelper.readableDatabase.query("SELECT $readProjection FROM $table WHERE $where", args).use { rows ->
        // Identities own user relations: REPLACE would delete those children on conflict.
        // Other targets are private copies or explicitly cleared, childless cache tables.
        val conflict = if (target == "content_identity") "IGNORE" else "REPLACE"
        val sql = "INSERT OR $conflict INTO $target ($projection) VALUES (${columns.joinToString(",") { "?" }})"
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = ArrayList<Array<Any?>>(64)
            while (batch.size < 64 && rows.moveToNext()) batch += Array<Any?>(columns.size) { i ->
                if (columns[i] == "catalogGeneration" && generation != null) generation
                else when (rows.getType(i)) {
                    android.database.Cursor.FIELD_TYPE_NULL -> null
                    android.database.Cursor.FIELD_TYPE_INTEGER -> rows.getLong(i)
                    android.database.Cursor.FIELD_TYPE_FLOAT -> rows.getDouble(i)
                    android.database.Cursor.FIELD_TYPE_BLOB -> rows.getBlob(i)
                    else -> rows.getString(i)
                }
            }
            if (batch.isEmpty()) break
            to.withTransaction { for (values in batch) targetDb.execSQL(sql, values) }
        }
    }
}

private fun wp23IndexRevision(db: SupportSQLiteDatabase, id: String, search: String) {
    val exists = db.query("SELECT documentId FROM wp19_search_documents WHERE itemId=? AND search=?", arrayOf(id, search)).use { it.moveToFirst() }
    if (exists) return
    db.execSQL("INSERT INTO wp19_search_documents(itemId,search) VALUES (?,?)", arrayOf(id, search))
    val document = db.query("SELECT last_insert_rowid()").use { check(it.moveToFirst()); it.getLong(0) }
    for (gram in wp19Grams(search)) db.execSQL("INSERT INTO wp19_search_grams VALUES (?,?)", arrayOf(gram, document))
}

private suspend fun wp23DeleteBatches(db: LibraryDb, table: String, where: String, args: Array<out Any>) {
    var cursor = Long.MIN_VALUE
    while (true) {
        currentCoroutineContext().ensureActive()
        val last = db.withTransaction {
            val sql = db.openHelper.writableDatabase
            val ids = sql.query("SELECT rowid FROM $table WHERE ($where) AND rowid>? ORDER BY rowid LIMIT 64",
                (args.toList() + cursor).toTypedArray()).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getLong(0)) }
            }
            if (ids.isNotEmpty()) sql.execSQL("DELETE FROM $table WHERE rowid IN (${ids.joinToString(",") { "?" }})", ids.toTypedArray())
            ids.lastOrNull()
        } ?: return
        cursor = last
    }
}

/** Idempotent and bounded. Only content/cache rows are reclaimed; identities own user state.
 * Called under the catalog mutation lock, also before startup exposes any repository flows.
 */
@VisibleForTesting
suspend fun wp23RecoverGenerations(context: Context, db: LibraryDb) {
    File(context.cacheDir, "wp23-catalog-stages").deleteRecursively()
    File(context.cacheDir, "wp23-guide-stages").deleteRecursively()
    val pending = db.openHelper.readableDatabase.query("SELECT 1 FROM catalog_generations LIMIT 1").use { it.moveToFirst() }
    if (pending) wp23CollectGenerations(db)
}

@VisibleForTesting
suspend fun wp23CollectGenerations(db: LibraryDb) {
    val tables = listOf("items", "category_counts", "catalog_stats", "catalog_derived_state")
    for (table in tables) wp23DeleteBatches(db, table,
        "catalogGeneration IN (SELECT generation FROM catalog_generations WHERE published=0)", emptyArray())
    // Removed content with user references is a retired locator, not active catalog data.
    // Keep its last committed row and the parent needed by backup/episode matching.
    val referenced = """(EXISTS(SELECT 1 FROM marks m WHERE m.id=items.id)
        OR EXISTS(SELECT 1 FROM collections c WHERE c.id=items.id)
        OR EXISTS(SELECT 1 FROM mappings m WHERE m.item=items.id)
        OR EXISTS(SELECT 1 FROM item_redirects r WHERE r.newId=items.id)
        OR EXISTS(SELECT 1 FROM items e WHERE e.parent=items.id AND (
            EXISTS(SELECT 1 FROM marks m WHERE m.id=e.id)
            OR EXISTS(SELECT 1 FROM collections c WHERE c.id=e.id)
            OR EXISTS(SELECT 1 FROM mappings m WHERE m.item=e.id)
            OR EXISTS(SELECT 1 FROM item_redirects r WHERE r.newId=e.id))))"""
    wp23DeleteBatches(db, "items", """catalogGeneration!=COALESCE((SELECT generation FROM catalog_heads h WHERE h.source=items.source),0)
        AND (EXISTS(SELECT 1 FROM wp23_active_items a WHERE a.id=items.id)
            OR NOT $referenced
            OR EXISTS(SELECT 1 FROM items n WHERE n.id=items.id AND n.catalogGeneration>items.catalogGeneration))""", emptyArray())
    for (table in tables.drop(1)) wp23DeleteBatches(db, table,
        "catalogGeneration!=COALESCE((SELECT generation FROM catalog_heads h WHERE h.source=$table.source),0)", emptyArray())
    // Do not remove a document still needed by either the active or a pending content row.
    wp23DeleteBatches(db, "wp19_search_documents", "NOT EXISTS(SELECT 1 FROM items i WHERE i.id=wp19_search_documents.itemId AND i.search=wp19_search_documents.search)", emptyArray())
    wp23DeleteBatches(db, "content_identity", """NOT EXISTS(SELECT 1 FROM items i WHERE i.id=content_identity.id)
        AND NOT EXISTS(SELECT 1 FROM marks m WHERE m.id=content_identity.id)
        AND NOT EXISTS(SELECT 1 FROM collections c WHERE c.id=content_identity.id)
        AND NOT EXISTS(SELECT 1 FROM mappings m WHERE m.item=content_identity.id)
        AND NOT EXISTS(SELECT 1 FROM item_redirects r WHERE r.newId=content_identity.id)""", emptyArray())
    db.withTransaction {
        db.openHelper.writableDatabase.execSQL("DELETE FROM catalog_generations")
    }
    Wp23GenerationProbe.hit("generation-cleanup")
}

/** Retain an unmatched row marked while the snapshot was being built, plus its parent.
 * This sparse repair uses live user state under the publication transaction. It deliberately
 * invalidates counts if necessary; readers use the reference query until bounded backfill.
 */
internal suspend fun wp23RetainLateState(db: LibraryDb, source: String, generation: Long,
    excluded: Set<String>): Int {
    val dao = db.library()
    val referenced = dao.carryProtectedIds(source).filter { it !in excluded }
    val sql = db.openHelper.writableDatabase
    val late = ArrayList<Item>()
    for (id in referenced) {
        val exists = sql.query("SELECT 1 FROM items WHERE catalogGeneration=? AND id=?", arrayOf(generation, id)).use { it.moveToFirst() }
        if (!exists) dao.item(id)?.let { late += it }
    }
    val rows = late.toMutableList()
    for (parent in late.map { it.parent }.filter { it.isNotBlank() }.distinct()) {
        val exists = sql.query("SELECT 1 FROM items WHERE catalogGeneration=? AND id=?", arrayOf(generation, parent)).use { it.moveToFirst() }
        if (!exists && rows.none { it.id == parent }) dao.item(parent)?.let { rows += it }
    }
    if (rows.isEmpty()) return 0
    dao.wp19WriteItems(rows.map { it.copy(catalogGeneration = generation, versionKey = it.id,
        isRepresentative = true, versionRank = 0, displayTitle = it.title, displayYear = it.year) })
    for (row in rows) wp23IndexRevision(sql, row.id, row.search)
    sql.execSQL("UPDATE catalog_derived_state SET phase='reset',cursor='' WHERE source=? AND catalogGeneration=?", arrayOf(source, generation))
    return rows.size
}

internal suspend fun wp23ShareVersionMarks(db: LibraryDb, source: String) {
    val keys = db.openHelper.readableDatabase.query("""SELECT DISTINCT i.versionKey FROM marks m
        JOIN wp23_active_items i ON i.id=m.id WHERE i.source=? AND i.kind IN ('MOVIE','SERIES') AND i.versionKey!=''""", arrayOf(source)).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getString(0)) }
    }
    val dao = db.library()
    for (key in keys) {
        val marks = dao.versionGroupMarks(key)
        val newest = marks.maxByOrNull { it.updated } ?: continue
        val shared = newest.copy(favorite = marks.any { it.favorite }, listed = marks.any { it.listed })
        for (id in dao.versionGroupIds(key)) dao.save(shared.copy(id = id))
    }
}
