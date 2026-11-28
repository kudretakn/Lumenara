package dev.lumenara.data

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Wp19SearchBackfillTest {
    @Test fun rowClockExcludesAcquisitionQuerySaveAndCommitAndStopsAtTwentyMs() = runTest {
        val fixture = Fixture(rows = 40, rowMillis = 4)
        val worker = fixture.worker()
        assertTrue(worker.runBatch())
        assertEquals(5, fixture.documents.size)
        assertEquals("005", fixture.state?.cursor)
        assertEquals(20L, worker.lastBatchRowWorkMillis)
        // 9 acquisition + 7 seed query + 20 row work + 3 state save + 6 commit.
        assertEquals(listOf("wp19_search_backfill_batch rows=5 ms=45 processed=5 rowMs=20 done=false"), fixture.logs)
        assertTrue(worker.runBatch())
        assertEquals("010", fixture.state?.cursor)
        assertTrue(fixture.logs.last().contains("processed=10"))
    }

    @Test fun softCapFinishesOneRowButDoesNotStartAnotherAfterTheDeadline() = runTest {
        for ((rowMillis, expectedRows) in listOf(7L to 3, 40L to 1)) {
            val fixture = Fixture(rows = 40, rowMillis = rowMillis)
            val worker = fixture.worker()
            assertTrue(worker.runBatch())
            assertEquals(expectedRows, fixture.documents.size)
            assertEquals(rowMillis * expectedRows, worker.lastBatchRowWorkMillis)
        }
        val capped = Fixture(rows = 40, rowMillis = 0)
        assertTrue(capped.worker().runBatch(limit = 8))
        assertEquals(8, capped.documents.size)
    }

    @Test fun runnerUsesRowWorkInsteadOfSlowTransactionTime() = runTest {
        val fixture = Fixture(rows = 160, rowMillis = 1)
        val worker = fixture.worker()
        val gate = StartupIdleGate(backgroundScope)
        gate.foreground(true)
        gate.onDraw()
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()
        Wp07MaintenanceRunner(BackgroundWorkQueue(gate), { false }, { fixture.now },
            budget = Wp07BatchBudget(maximumLimit = 16),
            batchWorkMillis = { worker.lastBatchRowWorkMillis }) { worker.runBatch(it) }.run()
        // Each full batch is 41ms overall, but only 16ms of row work: no limit shrink.
        assertTrue(fixture.limits.all { it == 16 })
        assertEquals(11, fixture.limits.size) // Ten batches and the empty tail.
        assertEquals(160, fixture.documents.size)
    }

    @Test fun completionReportsCommittedSessionCountsAndTimeOnceWithoutContent() = runTest {
        val fixture = Fixture(rows = 3, rowMillis = 2)
        val worker = fixture.worker()
        assertTrue(worker.runBatch(limit = 2))
        assertTrue(worker.runBatch(limit = 2))
        assertFalse(worker.runBatch(limit = 2))
        assertEquals(Wp19SearchState(cursor = "003", done = true), fixture.state)
        assertEquals(listOf(
            "wp19_search_backfill_batch rows=2 ms=29 processed=2 rowMs=4 done=false",
            "wp19_search_backfill_batch rows=1 ms=27 processed=3 rowMs=2 done=false",
            "wp19_search_backfill_batch rows=0 ms=25 processed=3 rowMs=0 done=true",
            "wp19_search_backfill_done rows=3 ms=81",
        ), fixture.logs)
        assertFalse(worker.runBatch())
        assertEquals(4, fixture.logs.size)
        assertEquals(0L, worker.lastBatchRowWorkMillis)
    }

    @Test fun emptyCatalogPublishesDoneAndAlreadyReadyCatalogDoesNotRepeatIt() = runTest {
        val fixture = Fixture(rows = 0)
        assertFalse(fixture.worker().runBatch())
        assertEquals(listOf(
            "wp19_search_backfill_batch rows=0 ms=25 processed=0 rowMs=0 done=true",
            "wp19_search_backfill_done rows=0 ms=25",
        ), fixture.logs)
        assertFalse(fixture.worker().runBatch())
        assertEquals(2, fixture.logs.size)
    }

    @Test fun failedCommitPublishesNoProgressAndRetryResumesTheCommittedCursor() = runTest {
        val fixture = Fixture(rows = 3)
        val worker = fixture.worker()
        fixture.failCommit = true
        try {
            worker.runBatch(limit = 2)
            fail("Expected a failed commit")
        } catch (_: IllegalStateException) { }
        assertNull(fixture.state)
        assertTrue(fixture.documents.isEmpty())
        assertTrue(fixture.logs.isEmpty())
        fixture.failCommit = false
        assertTrue(worker.runBatch(limit = 2))
        assertEquals("002", fixture.state?.cursor)
        assertTrue(fixture.logs.single().contains("processed=2"))
        // A restarted worker continues from the durable cursor; counts are session-local.
        val resumed = fixture.worker()
        assertTrue(resumed.runBatch())
        assertEquals("003", fixture.state?.cursor)
        assertFalse(resumed.runBatch())
        assertTrue(fixture.logs.last().startsWith("wp19_search_backfill_done rows=1 "))
    }

    @Test fun cancellationRollsBackPostingsAndCursorWithoutTelemetry() = runTest {
        val fixture = Fixture(rows = 3)
        fixture.onIndex = { if (fixture.documents.size == 1) throw CancellationException("cancel batch") }
        try {
            fixture.worker().runBatch()
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        assertNull(fixture.state)
        assertTrue(fixture.documents.isEmpty())
        assertTrue(fixture.grams.isEmpty())
        assertTrue(fixture.logs.isEmpty())
    }

    /** In-memory DAO with a transactional snapshot; the worker uses the real wp19Index writer. */
    private class Fixture(rows: Int, val rowMillis: Long = 2) : Wp19SearchDao {
        var now = 0L
        var state: Wp19SearchState? = null
        val seeds = (1..rows).map { Wp19SearchSeed(it.toString().padStart(3, '0'), "private title $it") }
        val documents = mutableMapOf<String, Wp19SearchDocument>()
        val grams = mutableListOf<Wp19SearchGram>()
        val logs = mutableListOf<String>()
        val limits = mutableListOf<Int>()
        var failCommit = false
        var onIndex: () -> Unit = { }

        fun worker() = Wp19SearchBackfill(this, { block ->
            val before = state
            val beforeDocuments = documents.toMap()
            val beforeGrams = grams.toList()
            now += 9
            try {
                val result = block()
                if (failCommit) error("failed commit")
                now += 6
                result
            } catch (failure: Throwable) {
                state = before
                documents.clear()
                documents.putAll(beforeDocuments)
                grams.clear()
                grams.addAll(beforeGrams)
                throw failure
            }
        }, { now }, logs::add)

        override fun wp19State() = state
        override fun wp19SaveState(state: Wp19SearchState) { now += 3; this.state = state }
        override fun wp19Seeds(cursor: String, limit: Int): List<Wp19SearchSeed> {
            now += 7
            limits += limit
            return seeds.filter { it.id > cursor }.take(limit)
        }
        override fun wp19Document(id: String) = documents[id]
        override fun wp19InsertDocument(row: Wp19SearchDocument): Long {
            val id = documents.size.toLong() + 1
            documents[row.itemId] = row.copy(documentId = id)
            return id
        }
        override fun wp19DeleteDocument(id: String) { documents.remove(id) }
        override fun wp19InsertGrams(rows: List<Wp19SearchGram>) {
            grams.addAll(rows)
            now += rowMillis
            onIndex()
        }
        override fun wp19SearchText(id: String) = seeds.firstOrNull { it.id == id }?.search
        override fun wp19SearchReady() = flowOf(state?.done == true)
        override suspend fun wp19ProbeSize(gram: Long) = grams.count { it.gram == gram }
        override fun wp19AllIndexed() = seeds.all { it.id in documents }
    }
}
