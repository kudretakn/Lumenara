package dev.lumenara.tv

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Real Room connections, including the private stage: no FK pragmas are relaxed. */
class Wp23ImportForeignKeyTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val source = Source("fresh", "Fresh", "sealed", false, 1, 70)

    @Test fun freshImportReimportAndDeleteReaddKeepImmediateForeignKeysAndUserState(): Unit = runBlocking(Dispatchers.IO) {
        fixture { db ->
            val dao = db.library()
            // More than one load batch; episode IDs sort before their series parent.
            val rows = listOf(row("episode", "EPISODE").copy(parent = "fresh:series"), row("series", "SERIES")) +
                (0 until 68).map { row("movie-$it", "MOVIE") }
            prepared(db, source, rows).use { stage ->
                // Before this fix load() threw code 787 inserting wp22_inputs here:
                // content_identity/items existed, but the live sources parent did not.
                stage.load()
                assertNull(dao.source(source.id))
                assertNull(dao.item(rows.first().id))
                assertNull(dao.wp22State(source.id))
                assertEquals(0, scalar(db, "SELECT COUNT(*) FROM wp22_inputs"))
                assertIntegrity(db)
                db.withTransaction { stage.publish(source) }
                stage.finish()
            }
            val mark = Mark(rows.first().id, true, true, 25, 100, 7)
            dao.save(mark)
            dao.collection(Member(mark.id, "Saved"))
            dao.redirect(ItemRedirect("old-episode", mark.id))
            db.guide().put(Feed("feed", source.id, "sealed"))
            db.guide().map(Mapping(mark.id, "feed", "channel"))
            assertEquals(Wp22CatalogState(source.id, WP22_COMPUTATION_VERSION), dao.wp22State(source.id))
            assertEquals(69, scalar(db, "SELECT COUNT(*) FROM wp22_inputs"))
            // A successful initial import must not force another snapshot on an unchanged body.
            assertEquals(Wp22Work(), Wp22Incremental(db).prepare(source.id, bodyChanged = false))
            val before = dao.browseTotal(source.id, "MOVIE", "", "", "").first()
            prepared(db, source, rows.map { it.copy(summary = "refreshed", generation = 2) }).use { stage ->
                stage.load()
                assertEquals(before, dao.browseTotal(source.id, "MOVIE", "", "", "").first())
                assertEquals(before, dao.browseTotal(source.id, "MOVIE", "Films", "", "").first())
                db.withTransaction { stage.publish(source.copy(refreshed = 2)) }
                stage.finish()
                // Old totals still exist until collection; only the published totals count.
                assertEquals(before, dao.browseTotal(source.id, "MOVIE", "", "", "").first())
            }
            wp23CollectGenerations(db)
            assertEquals(mark, dao.mark(mark.id))
            assertEquals(Member(mark.id, "Saved"), dao.member(mark.id))
            assertEquals(mark.id, dao.redirectedId("old-episode"))
            assertEquals(Mapping(mark.id, "feed", "channel"), db.guide().mapping(mark.id).first())
            assertEquals("refreshed", dao.item(mark.id)?.summary)
            assertIntegrity(db)

            dao.deleteSource(source.id)
            for (table in listOf("content_identity", "items", "marks", "collections", "mappings",
                "item_redirects", "catalog_heads", "wp22_inputs", "wp22_catalog_state", "feeds")) {
                assertEquals(table, 0, scalar(db, "SELECT COUNT(*) FROM $table"))
            }
            assertIntegrity(db)
            // Reuse the same logical IDs, as restore/source re-add may do.
            prepared(db, source, rows).use { stage ->
                stage.load()
                db.withTransaction { stage.publish(source) }
                stage.finish()
            }
            wp23CollectGenerations(db)
            assertEquals(70, dao.count(source.id))
            assertNull(dao.mark(mark.id))
            assertIntegrity(db)
        }
    }

    @Test fun restorePreparesNewSourcesBeforeAtomicPublishAndCanRetryRolledBackCommit(): Unit = runBlocking(Dispatchers.IO) {
        fixture { db ->
            val other = source.copy(id = "other")
            val episode = row("episode", "EPISODE").copy(parent = "fresh:series")
            prepared(db, source, listOf(episode, row("series", "SERIES"))).use { first ->
                prepared(db, other, listOf(row("movie", "MOVIE").copy(id = "other:movie", source = other.id))).use { second ->
                    first.load()
                    second.load()
                    assertTrue(db.library().snapshot().isEmpty())
                    val mark = Mark(episode.id, position = 40, duration = 100)
                    val rollback = IllegalStateException("rollback restore")
                    assertSame(rollback, runCatching {
                        db.withTransaction {
                            // Import carry can write user relations before source publication;
                            // the already loaded identities, not sources/items, own these FKs.
                            db.library().save(mark)
                            first.publish(source)
                            second.publish(other)
                            throw rollback
                        }
                    }.exceptionOrNull())
                    assertTrue(db.library().snapshot().isEmpty())
                    assertNull(db.library().mark(mark.id))
                    assertIntegrity(db)
                    db.withTransaction {
                        first.publish(source)
                        second.publish(other)
                        db.library().save(mark)
                        db.guide().put(Feed("restored-feed", source.id, "sealed"))
                        db.guide().map(Mapping(mark.id, "restored-feed", "channel"))
                    }
                    first.finish()
                    second.finish()
                    assertEquals(mark, db.library().mark(mark.id))
                    assertNotNull(db.library().wp22State(source.id))
                    assertNotNull(db.library().wp22State(other.id))
                    wp23CollectGenerations(db)
                    assertIntegrity(db)
                }
            }
        }
    }

    @Test fun interruptedPostPublishCacheRemainsIncompleteAndRebuildsOnNextPreparation(): Unit = runBlocking(Dispatchers.IO) {
        fixture { db ->
            val rows = listOf(row("movie", "MOVIE"))
            prepared(db, source, rows).use { stage ->
                stage.load()
                db.withTransaction { stage.publish(source) }
                // Simulate interruption after publication, before the optional cache copy.
            }
            wp23RecoverGenerations(context, db)
            assertEquals(rows.single().id, db.library().item(rows.single().id)?.id)
            assertNull(db.library().wp22State(source.id))
            prepared(db, source, rows).use { stage ->
                stage.load()
                db.withTransaction { stage.publish(source) }
                stage.finish()
            }
            assertNotNull(db.library().wp22State(source.id))
            assertEquals(1, scalar(db, "SELECT COUNT(*) FROM wp22_inputs"))
            assertIntegrity(db)
        }
    }

    private suspend fun prepared(db: LibraryDb, owner: Source, rows: List<Item>): Wp23CatalogStage {
        val stage = Wp23CatalogStage.create(context, db, owner)
        try {
            stage.database.library().save(rows)
            Wp22Incremental(stage.database).prepare(owner.id, bodyChanged = true)
            assertIntegrity(stage.database)
            return stage
        } catch (failure: Throwable) { stage.close(); throw failure }
    }

    private fun row(id: String, kind: String) = Item("fresh:$id", source.id, id, "Films", kind,
        "", "sealed", id, 1, "")

    private suspend fun fixture(block: suspend (LibraryDb) -> Unit) {
        val name = "wp23-fk-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, LibraryDb::class.java, name).build()
        try { block(db) } finally { db.close(); context.deleteDatabase(name) }
    }

    private fun scalar(db: LibraryDb, sql: String): Int = db.openHelper.readableDatabase.query(sql).use {
        assertTrue(it.moveToFirst()); it.getInt(0)
    }

    private fun assertIntegrity(db: LibraryDb) {
        assertEquals(1, scalar(db, "PRAGMA foreign_keys"))
        assertEquals(0, scalar(db, "PRAGMA defer_foreign_keys"))
        db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        db.openHelper.readableDatabase.query("PRAGMA integrity_check").use {
            assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0)); assertFalse(it.moveToNext())
        }
    }
}
