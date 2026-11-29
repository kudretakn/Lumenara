package dev.lumenara.tv

import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

class S36HubSeriesQueryTest {
    @Test fun activeCaptionObservationTracksProgressAndLegacyProjectionCompletion() = runBlocking {
        val db = database()
        try {
            val dao = db.library()
            dao.save(Source("source", "Fixture", "", false, 0, 3))
            val rows = (1..2).map { episode("series", it) }
            saveFixture(db, listOf(series("series")) + rows.map {
                it.copy(episodeVersion = 0, title = "Show S1E${it.episodeNumber}")
            })
            val updates = Channel<S36HubContinuation?>(Channel.UNLIMITED)
            val observation = launch { dao.s36HubContinuation("series", emptyList()).collect { updates.send(it) } }
            suspend fun next() = withTimeout(5_000) { updates.receive() }
            try {
                assertEquals(rows[0].id, next()?.id)
                dao.save(Mark(rows[0].id, position = 50, duration = 100, updated = 1))
                assertEquals(50L, next()?.position)
                dao.save(Mark(rows[0].id, position = 90, duration = 100, updated = 2))
                assertEquals(rows[1].id, next()?.id)
                // Projection completion must switch the active reader without a caption gap.
                saveFixture(db, rows)
                dao.save(Mark(rows[1].id, position = 20, duration = 100, updated = 3))
                val resumed = next()
                assertEquals(rows[1].id, resumed?.id)
                assertEquals(20L, resumed?.position)
            } finally { observation.cancelAndJoin(); updates.close() }
        } finally { db.close() }
    }

    @Test fun severalFiveThousandEpisodeSeriesReturnOnlyTheSelectedScalarRow() = runBlocking {
        val captured = AtomicReference<Pair<String, List<Any?>>>()
        val db = database(captured)
        try {
            val dao = db.library()
            dao.save(Source("source", "Fixture", "", false, 0, 15003))
            val groups = (1..3).map { group ->
                val parent = "series-$group"
                val rows = (1..5000).map { episode(parent, it) }
                saveFixture(db, listOf(series(parent)) + rows)
                val marks = listOf(Mark(rows[100].id, position = 90, duration = 100, updated = 10),
                    Mark(rows[2500].id, position = 41, duration = 100, updated = 20),
                    Mark(rows[4999].id, position = 10, duration = 0, updated = 20))
                db.withTransaction { marks.forEach { dao.save(it) } }
                rows to marks
            }
            for ((rows, marks) in groups) {
                val expected = withContext(Dispatchers.Default) { rows.continueItem(marks) }
                val actual = dao.s36HubContinuation(rows.first().parent, emptyList()).first()
                assertEquals(expected?.id, actual?.id)
                assertEquals(marks.single { it.id == actual?.id }.position, actual?.position)
                val (sql, args) = checkNotNull(captured.get())
                db.openHelper.readableDatabase.query(SimpleSQLiteQuery(sql, args.toTypedArray())).use { cursor ->
                    assertEquals("One row crosses the Room boundary for a ready series", 1, cursor.count)
                    assertEquals(setOf("legacy", "id", "season", "episode", "position", "duration", "updated"),
                        cursor.columnNames.toSet())
                }
                val plan = db.openHelper.readableDatabase.query(
                    SimpleSQLiteQuery("EXPLAIN QUERY PLAN $sql", args.toTypedArray())
                ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(3)) }.joinToString("\n") }
                assertTrue("Episode reads must probe the parent index: $plan", plan.contains("parent=?"))
                assertFalse("No full items-table scan: $plan", Regex("SCAN (?:TABLE )?items\\b").containsMatchIn(plan))
            }
        } finally { db.close() }
    }

    @Test fun readyAndMixedLegacyQueriesPreserveTiesThresholdVisibilityAndParentIdentity() = runBlocking {
        val db = database()
        try {
            val dao = db.library()
            dao.save(Source("source", "Fixture", "", false, 0, 20))
            val parent = series("series")
            val rows = listOf(episode(parent.id, 1), episode(parent.id, 1).copy(id = "duplicate-number"),
                episode(parent.id, 2), episode(parent.id, 100), episode(parent.id, 101),
                episode(parent.id, 102).copy(category = "Adult"))
            // A sibling version's newer progress must never enter this parent's selection.
            saveFixture(db, listOf(parent, series("sibling"), episode("sibling", 1)) + rows)
            val cases = listOf(emptyList(),
                listOf(Mark(rows[0].id, position = 89, duration = 100, updated = 4),
                    Mark(rows[2].id, position = 20, duration = 100, updated = 4)),
                listOf(Mark(rows[0].id, position = 90, duration = 100, updated = 4),
                    Mark(rows[1].id, position = 90, duration = 100, updated = 4)),
                listOf(Mark(rows[3].id, position = 90, duration = 100, updated = 5)),
                listOf(Mark(rows[2].id, position = 20, duration = 0, updated = 5)),
                listOf(Mark(rows[5].id, position = 20, duration = 100, updated = 99)),
                rows.map { Mark(it.id, position = 90, duration = 100, updated = 1) })
            for (legacy in listOf(false, true)) {
                val fixture = if (!legacy) rows else rows.mapIndexed { index, row ->
                    if (index % 2 == 0) row.copy(episodeVersion = 0,
                        title = "Show S${row.episodeSeason}E${row.episodeNumber}") else row
                }
                saveFixture(db, fixture)
                for (marks in cases) {
                    db.withTransaction {
                        rows.forEach { dao.save(Mark(it.id)) }
                        marks.forEach { dao.save(it) }
                        dao.save(Mark("sibling-1", position = 50, duration = 100, updated = 1000))
                    }
                    for (hidden in listOf(emptyList(), listOf("Adult"))) {
                        val expected = withContext(Dispatchers.Default) {
                            fixture.filter { it.category !in hidden }.continueItem(marks)
                        }
                        val actual = dao.s36HubContinuation(parent.id, hidden).first()
                        assertEquals("legacy=$legacy hidden=$hidden marks=$marks", expected?.id, actual?.id)
                        expected?.let { item ->
                            val episode = item.seriesEpisode(marks.firstOrNull { it.id == item.id })
                            assertEquals(S36HubContinuation(episode.id, episode.season, episode.episode,
                                episode.position, episode.duration, episode.updated), actual)
                        }
                    }
                }
                assertNull(dao.s36HubContinuation(parent.id, listOf(parent.category)).first())
            }
            assertNull(dao.s36HubContinuation("missing", emptyList()).first())
        } finally { db.close() }
    }

    // Preserve deliberately legacy projections while satisfying the schema-17 identity FK.
    private suspend fun saveFixture(db: LibraryDb, rows: List<Item>) = db.withTransaction {
        val dao = db.library()
        dao.wp23Identities(rows.map { Wp23ContentIdentity(it.id, it.source) })
        dao.wp19SaveItems(rows)
        db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    private fun database(captured: AtomicReference<Pair<String, List<Any?>>> = AtomicReference()): LibraryDb =
        Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LibraryDb::class.java)
            .setQueryCallback({ sql, args -> if (sql.contains("WITH pending AS")) captured.set(sql to args.toList()) },
                Executor { it.run() }).build()

    private fun series(id: String) = Item(id, "source", id, "Series", "SERIES", "", "", "", 1, "")
    private fun episode(parent: String, number: Int) = Item("$parent-$number", "source", "Unparseable provider title",
        "Series", "EPISODE", "", "", "", 1, "", parent = parent, episodeVersion = 1,
        episodeSeason = (number - 1) / 100 + 1, episodeNumber = (number - 1) % 100 + 1)
}
