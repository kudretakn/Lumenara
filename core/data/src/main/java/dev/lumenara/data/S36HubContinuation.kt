package dev.lumenara.data

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import dev.lumenara.catalog.SeriesEpisode
import dev.lumenara.catalog.episodeName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext

/** Caption/progress only: no Item construction, artwork, URL or playback hydration. */
data class S36HubContinuation(val id: String, val season: Int, val episode: Int,
    val position: Long, val duration: Long, val updated: Long)

data class S36HubContinuationRow(val legacy: Boolean, @Embedded val progress: S36HubContinuation)

data class S36LegacyEpisodeProgress(val id: String, val title: String, val category: String,
    val episodeVersion: Int, val episodeSeason: Int, val episodeNumber: Int,
    val position: Long, val duration: Long, val updated: Long)

// COALESCE stops at the first candidate; Room materializes at most one scalar row.
// Latest's id ASC preserves maxWithOrNull's first-in-ordered-list tie behavior.
internal const val S36_HUB_CONTINUATION_SQL = """
    WITH pending AS (
        SELECT 1 FROM wp23_active_items WHERE parent=:id AND episodeVersion!=1 AND category NOT IN (:hidden)
            AND NOT EXISTS(SELECT 1 FROM wp23_active_items s WHERE s.id=:id AND s.category IN (:hidden)) LIMIT 1
    ), visible AS (
        SELECT i.id,i.episodeSeason AS season,i.episodeNumber AS episode,
            COALESCE(m.position,0) AS position,COALESCE(m.duration,0) AS duration,
            COALESCE(m.updated,0) AS updated
        FROM wp23_active_items i LEFT JOIN marks m ON m.id=i.id
        WHERE i.parent=:id AND i.category NOT IN (:hidden)
            AND NOT EXISTS(SELECT 1 FROM wp23_active_items s WHERE s.id=:id AND s.category IN (:hidden))
            AND NOT EXISTS(SELECT 1 FROM pending)
    ), latest AS (
        SELECT * FROM visible WHERE position>0
        ORDER BY updated DESC,season DESC,episode DESC,id ASC LIMIT 1
    ), chosen AS (
        SELECT COALESCE(
            (SELECT id FROM visible
            WHERE position>0 AND NOT(duration>0 AND position>=duration*0.90)
            ORDER BY updated DESC,id DESC LIMIT 1),
            (SELECT v.id FROM visible v CROSS JOIN latest l
            WHERE (v.season>l.season OR v.season=l.season AND v.episode>l.episode
                OR v.season=l.season AND v.episode=l.episode AND v.id>l.id)
                AND NOT(v.duration>0 AND v.position>=v.duration*0.90)
            ORDER BY v.season,v.episode,v.id LIMIT 1),
            (SELECT id FROM visible
            WHERE NOT(duration>0 AND position>=duration*0.90)
            ORDER BY season,episode,id LIMIT 1),
            (SELECT id FROM visible ORDER BY season,episode,id LIMIT 1)) AS id
    ) SELECT 1 AS legacy,'' AS id,0 AS season,0 AS episode,0 AS position,0 AS duration,0 AS updated FROM pending
        UNION ALL
        SELECT 0 AS legacy,v.* FROM visible v WHERE v.id=(SELECT id FROM chosen)
        LIMIT 1
"""

@Dao
interface S36HubSeriesDao {
    @Query(S36_HUB_CONTINUATION_SQL)
    fun s36StoredContinuation(id: String, hidden: List<String>): Flow<S36HubContinuationRow?>

    @Query("""SELECT i.id,i.title,i.category,i.episodeVersion,i.episodeSeason,i.episodeNumber,
        COALESCE(m.position,0) AS position,COALESCE(m.duration,0) AS duration,COALESCE(m.updated,0) AS updated
        FROM wp23_active_items i LEFT JOIN marks m ON m.id=i.id WHERE i.parent=:id AND i.category NOT IN (:hidden)
        AND NOT EXISTS(SELECT 1 FROM wp23_active_items s WHERE s.id=:id AND s.category IN (:hidden))""")
    fun s36LegacyProgress(id: String, hidden: List<String>): Flow<List<S36LegacyEpisodeProgress>>
}

@OptIn(ExperimentalCoroutinesApi::class)
fun S36HubSeriesDao.s36HubContinuation(id: String, hidden: List<String>): Flow<S36HubContinuation?> =
    s36StoredContinuation(id, hidden).mapLatest { row ->
        if (row?.legacy == true) s36LegacyContinuation(s36LegacyProgress(id, hidden).first())
        else row?.progress
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

/** Retain episodes()'s exact category/parent visibility and source/version identity. */
@OptIn(ExperimentalCoroutinesApi::class)
fun Repository.s36HubContinuation(id: String): Flow<S36HubContinuation?> =
    hidden.flatMapLatest { library.s36HubContinuation(id, it) }.flowOn(Dispatchers.Default)

/** Only upgraded/partially projected series need parsing/sorting, always off the caller. */
internal suspend fun s36LegacyContinuation(rows: List<S36LegacyEpisodeProgress>): S36HubContinuation? =
    withContext(Dispatchers.Default) {
        val ordered = rows.map { row ->
            val name = if (row.episodeVersion == 1) null else episodeName(row.title, row.category)
            SeriesEpisode(row.id, name?.season ?: row.episodeSeason, name?.episode ?: row.episodeNumber,
                row.position, row.duration, row.updated)
        }.sortedWith(compareBy({ it.season }, { it.episode }, { it.id }))
        wp22ContinueOrdered(ordered)?.let {
            S36HubContinuation(it.id, it.season, it.episode, it.position, it.duration, it.updated)
        }
    }
