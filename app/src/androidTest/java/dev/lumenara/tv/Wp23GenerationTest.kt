package dev.lumenara.tv

import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class Wp23GenerationTest {
    @Test fun stagedRevisionIsInvisibleAndCleanupPreservesEveryUserRelation() {
        runBlocking(Dispatchers.IO) {
            fixture { context, db, source ->
                seed(db, source, 12)
                val dao = db.library()
                val id = "s:000000"
                val mark = Mark(id, true, true, 750, 1000, 23)
                dao.save(mark)
                dao.collection(Member(id, "Saved"))
                db.guide().put(Feed("feed", source.id, "sealed"))
                db.guide().map(Mapping(id, "feed", "channel"))
                val now = System.currentTimeMillis()
                val programme = Slot("feed", "channel", now - 1000, now + 60_000, "Programme", "", "programme")
                db.guide().slots(listOf(programme))
                val guideBefore = dao.liveNow(listOf(dao.item(id)!!), now).first()
                assertEquals(listOf(LiveNow(id, programme)), guideBefore)
                dao.redirect(ItemRedirect("old-id", id))
                val before = dao.browse("s", "LIVE", "", "station", "", 80).first().map { it.id }
                val beforeCount = dao.liveCount("s", "", "", "").first()
                Wp23CatalogStage.create(context, db, source).use { stage ->
                    stage.database.openHelper.writableDatabase.execSQL("UPDATE items SET summary='new' WHERE source='s'")
                    stage.load()
                    assertEquals("old", dao.item(id)?.summary)
                    assertEquals(before, dao.browse("s", "LIVE", "", "station", "", 80).first().map { it.id })
                    assertEquals(beforeCount, dao.liveCount("s", "", "", "").first())
                    // A user write after preparation must survive the pointer switch unchanged.
                    dao.save(mark.copy(position = 850, updated = 24))
                    db.withTransaction { stage.publish(source.copy(count = 12, refreshed = 2)) }
                    assertEquals("new", dao.item(id)?.summary)
                    db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM wp23_active_items WHERE summary='new'").use {
                        assertTrue(it.moveToFirst()); assertEquals(12, it.getInt(0))
                    }
                    assertEquals(before, dao.browse("s", "LIVE", "", "station", "", 80).first().map { it.id })
                    assertEquals(beforeCount, dao.liveCount("s", "", "", "").first())
                    wp23CollectGenerations(db)
                    assertEquals(mark.copy(position = 850, updated = 24), dao.mark(id))
                    assertEquals(Member(id, "Saved"), dao.member(id))
                    assertEquals(Mapping(id, "feed", "channel"), db.guide().mapping(id).first())
                    assertEquals(id, dao.redirectedId("old-id"))
                    assertEquals(guideBefore, dao.liveNow(listOf(dao.item(id)!!), now).first())
                    db.openHelper.readableDatabase.query("SELECT DISTINCT catalogGeneration FROM items").use {
                        assertTrue(it.moveToFirst()); assertEquals(stage.generation, it.getLong(0)); assertFalse(it.moveToNext())
                    }
                    // Independent reference predicates: no indexed candidate or prepared count.
                    val reference = db.openHelper.readableDatabase.query("SELECT id FROM wp23_active_items WHERE kind='LIVE' AND instr(search,'station')>0 ORDER BY sortKey,id").use {
                        buildList { while (it.moveToNext()) add(it.getString(0)) }
                    }
                    assertEquals(reference, dao.browse("s", "LIVE", "", "station", "", 80).first().map { it.id })
                    assertForeignKeys(db)
                }
            }
        }
    }

    @Test fun sourceRefreshPreservesGlobalRecencyAndProviderOrder() {
        runBlocking(Dispatchers.IO) {
            fixture { context, db, source ->
                seed(db, source, 3)
                val other = Source("other", "Other", "sealed", false, 1, 1)
                db.library().save(other)
                db.library().save(listOf(Item("other:latest", other.id, "Latest", "News", "LIVE", "latest",
                    "sealed", "latest", 1, "")))
                val before = db.library().browse("", "LIVE", "", "", "recent", 80).first().map { it.id }
                val channel = db.library().providerChannel(source.id, 0, emptyList())!!.id
                Wp23CatalogStage.create(context, db, source).use { stage ->
                    stage.load()
                    db.withTransaction { stage.publish(source) }
                }
                wp23CollectGenerations(db)
                assertEquals(before, db.library().browse("", "LIVE", "", "", "recent", 80).first().map { it.id })
                assertEquals(channel, db.library().providerChannel(source.id, 0, emptyList())!!.id)
            }
        }
    }

    @Test fun retiredMarkedLocatorRemainsAvailableToBackupAndCarry() {
        runBlocking(Dispatchers.IO) {
            fixture { context, db, source ->
                seed(db, source, 4)
                val saved = Mark("s:000000", true, true, 500, 1000, 10)
                db.library().save(saved)
                Wp23CatalogStage.create(context, db, source).use { stage ->
                    stage.database.openHelper.writableDatabase.execSQL("DELETE FROM items WHERE id='s:000000'")
                    stage.load()
                    db.withTransaction { stage.publish(source.copy(count = 3)) }
                }
                wp23CollectGenerations(db)
                assertNull(db.library().item(saved.id))
                assertEquals(saved, db.library().mark(saved.id))
                assertEquals("sealed", db.library().wp23RetiredItem(saved.id)?.encryptedUrl)
                assertEquals(listOf(saved.id), db.library().wp23RetiredCarryRows(source.id).map { it.id })
                assertForeignKeys(db)
            }
        }
    }

    @Test fun abandonedReadyGenerationIsRemovedAndRecoveryIsIdempotent() {
        runBlocking(Dispatchers.IO) {
            fixture { context, db, source ->
                seed(db, source, 4)
                Wp23CatalogStage.create(context, db, source).use { stage ->
                    stage.database.openHelper.writableDatabase.execSQL("UPDATE items SET summary='unpublished'")
                    stage.load()
                    assertEquals("old", db.library().item("s:000000")?.summary)
                }
                wp23RecoverGenerations(context, db)
                wp23RecoverGenerations(context, db)
                assertEquals("old", db.library().item("s:000000")?.summary)
                db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM items").use {
                    assertTrue(it.moveToFirst()); assertEquals(4, it.getInt(0))
                }
                db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM catalog_generations").use {
                    assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
                }
                assertTrue(File(context.cacheDir, "wp23-catalog-stages").listFiles().orEmpty().isEmpty())
                assertForeignKeys(db)
            }
        }
    }

    /** One 39,682-row fixture, bounded batches and a concurrent real Room mark writer.
     * Timings are emulator acceptance evidence only; the lead repeats on API28/Mi Box.
     */
    @Test fun largeSnapshotBoundsPublicationContentionAndAdditionalHeap() {
        runBlocking(Dispatchers.IO) {
            withTimeout(180_000) {
                fixture { context, db, source ->
                    seed(db, source, 39_682)
                    val dao = db.library()
                    val running = AtomicBoolean(true)
                    val runtime = Runtime.getRuntime()
                    val initialHeap = runtime.totalMemory() - runtime.freeMemory()
                    val peakHeap = AtomicLong(initialHeap)
                    val marks = ArrayList<Long>()
                    val writer = launch(Dispatchers.IO) {
                        while (running.get()) {
                            val start = SystemClock.elapsedRealtimeNanos()
                            db.withTransaction {
                                val previous = dao.mark("s:000000") ?: Mark("s:000000")
                                dao.save(previous.copy(position = previous.position + 1, updated = previous.updated + 1))
                            }
                            if (marks.size < 30_000) marks += SystemClock.elapsedRealtimeNanos() - start
                            val heap = runtime.totalMemory() - runtime.freeMemory()
                            peakHeap.updateAndGet { maxOf(it, heap) }
                            delay(5)
                        }
                    }
                    val publications = ArrayList<Long>()
                    try {
                        Wp23CatalogStage.create(context, db, source).use { stage ->
                            stage.database.openHelper.writableDatabase.execSQL("UPDATE items SET summary='new'")
                            stage.load()
                            // Repeated transactions isolate the final writer hold from parsing,
                            // staging and cache work; every iteration exercises production publish.
                            repeat(20) { attempt ->
                                db.withTransaction { dao.wp23Head(Wp23CatalogHead(source.id, 0)) }
                                val start = SystemClock.elapsedRealtimeNanos()
                                db.withTransaction { stage.publish(source.copy(refreshed = 2L + attempt, count = 39_682)) }
                                publications += SystemClock.elapsedRealtimeNanos() - start
                            }
                            wp23CollectGenerations(db)
                            assertEquals(39_682, dao.count(source.id))
                            assertTrue(dao.mark("s:000000")!!.position > 0)
                            assertForeignKeys(db)
                        }
                    } finally {
                        running.set(false)
                        writer.cancelAndJoin()
                    }
                    fun p95(samples: List<Long>): Double {
                        assertTrue("No measurement samples", samples.isNotEmpty())
                        val sorted = samples.sorted()
                        return sorted[((sorted.size * 95 + 99) / 100 - 1).coerceAtLeast(0)] / 1_000_000.0
                    }
                    val publicationMs = p95(publications)
                    val markMs = p95(marks)
                    val heap = (peakHeap.get() - initialHeap).coerceAtLeast(0)
                    Log.i("LumenaraBenchmark", "wp=23 items=39682 publishP95Ms=$publicationMs markP95Ms=$markMs additionalHeapBytes=$heap")
                    assertTrue("Publication p95=$publicationMs ms", publicationMs < 250)
                    assertTrue("Concurrent mark p95=$markMs ms", markMs < 100)
                    assertTrue("Additional Java heap=$heap bytes", heap <= 64L * 1024 * 1024)
                }
            }
        }
    }

    private suspend fun seed(db: LibraryDb, source: Source, count: Int) {
        db.library().save(source.copy(count = count))
        for (start in 0 until count step 64) {
            db.library().save((start until minOf(start + 64, count)).map { number ->
                Item("s:${number.toString().padStart(6, '0')}", source.id, "Station $number", "News", "LIVE", "channel",
                    "sealed", "station", 1, "", summary = "old")
            })
        }
        Wp22Incremental(db).prepare(source.id, bodyChanged = true, generation = 1)
    }

    private suspend fun fixture(block: suspend (android.content.Context, LibraryDb, Source) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "wp23-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, LibraryDb::class.java, name)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).build()
        try { block(context, db, Source("s", "Fixture", "sealed", false, 1, 0)) }
        finally { db.close(); context.deleteDatabase(name) }
    }

    private fun assertForeignKeys(db: LibraryDb) {
        db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }
}
