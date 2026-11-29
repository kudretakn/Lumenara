package dev.lumenara.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class S36HubContinuationTest {
    @Test fun mixedLegacyProjectionMatchesExistingContinuationForSparseMarksAndTies() = runBlocking {
        val rows = (1..205).map { number ->
            val row = episode(number)
            if (number % 2 == 0) row.wp22ProjectEpisode() else row
        } + episode(1).copy(id = "duplicate-number")
        val random = Random(36)
        val cases = listOf(emptyList(),
            rows.map { Mark(it.id, position = 90, duration = 100, updated = 1) },
            listOf(Mark("episode-100", position = 90, duration = 100, updated = 9))) + (1..80).map {
            rows.filter { random.nextInt(4) == 0 }.map {
                Mark(it.id, position = listOf(0L, 10L, 89L, 90L, 100L)[random.nextInt(5)],
                    duration = if (random.nextBoolean()) 100 else 0, updated = random.nextLong(4))
            } + Mark("orphan", position = 50, duration = 100, updated = 1000)
        }
        for (marks in cases) {
            val expected = rows.continueItem(marks)
            val actual = s36LegacyContinuation(progress(rows, marks))
            assertEquals(expected?.id, actual?.id)
            expected?.let { item ->
                val episode = item.seriesEpisode(marks.firstOrNull { it.id == item.id })
                assertEquals(S36HubContinuation(episode.id, episode.season, episode.episode,
                    episode.position, episode.duration, episode.updated), actual)
            }
        }
        assertNull(s36LegacyContinuation(emptyList()))
    }

    @Test fun fiveThousandLegacyRowsAreNeverInspectedOnTheCallingThread() = runBlocking {
        val caller = Thread.currentThread()
        val fixture = progress((1..5000).map(::episode).reversed(), emptyList())
        val guarded = object : AbstractList<S36LegacyEpisodeProgress>() {
            override val size: Int get() {
                check(Thread.currentThread() !== caller) { "Legacy projection inspected rows on the caller" }
                return fixture.size
            }
            override fun get(index: Int): S36LegacyEpisodeProgress {
                check(Thread.currentThread() !== caller) { "Legacy parsing/sorting ran on the caller" }
                return fixture[index]
            }
        }
        assertEquals("episode-1", s36LegacyContinuation(guarded)?.id)
        // Ready numbers remain authoritative even when provider titles disagree with them.
        val stored = fixture.map { it.copy(episodeVersion = 1, episodeSeason = 7, episodeNumber = 9,
            title = "Incorrect S1E1", category = "Season 1") }
        val next = s36LegacyContinuation(stored)
        assertEquals(7, next?.season)
        assertEquals(9, next?.episode)
    }

    private fun progress(rows: List<Item>, marks: List<Mark>): List<S36LegacyEpisodeProgress> {
        val byId = marks.associateBy { it.id }
        return rows.map { row ->
            val mark = byId[row.id]
            S36LegacyEpisodeProgress(row.id, row.title, row.category, row.episodeVersion,
                row.episodeSeason, row.episodeNumber, mark?.position ?: 0, mark?.duration ?: 0, mark?.updated ?: 0)
        }
    }

    private fun episode(number: Int) = Item("episode-$number", "source",
        "Show S${(number - 1) / 100 + 1}E${(number - 1) % 100 + 1} - Arrival", "Series", "EPISODE",
        "", "", "", 1, "", parent = "series")
}
