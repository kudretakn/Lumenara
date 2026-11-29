package dev.lumenara.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import java.io.Closeable
import java.io.File
import java.util.UUID

/** Validate/decompress/parse XML before acquiring the live database writer. The final guide
 * replacement remains one transaction, preserving the existing feed-level atomicity contract.
 */
internal class Wp23GuideStage(context: Context, private val source: Source, private val feed: Feed) : Closeable {
    private val directory = File(context.cacheDir, "wp23-guide-stages/${UUID.randomUUID()}")
        .also { check(it.mkdirs()) }
    val database: LibraryDb = Room.databaseBuilder(context.applicationContext, LibraryDb::class.java,
        File(directory, "guide.db").absolutePath).build()

    suspend fun prepare() { database.library().save(source) }

    suspend fun publish(live: LibraryDb) = live.withTransaction {
        live.guide().put(feed)
        live.guide().clear(feed.id)
        live.guide().clearNames(feed.id)
        wp23Copy(database, live, "epgNames", "feed=?", arrayOf(feed.id))
        wp23Copy(database, live, "programmes", "feed=?", arrayOf(feed.id))
    }

    override fun close() {
        database.close()
        directory.deleteRecursively()
    }
}
