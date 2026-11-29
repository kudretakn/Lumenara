package dev.lumenara.tv

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.data.LibraryDb
import dev.lumenara.data.Mark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.UUID

class Wp23MigrationTest {
    @Test fun rolledBackSchemaChangeCanBeRetriedWithoutLosingRelations() {
        runBlocking(Dispatchers.IO) {
            val test = InstrumentationRegistry.getInstrumentation()
            val context = test.targetContext
            val name = "wp23-migration-${UUID.randomUUID()}.db"
            try {
                context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { raw ->
                    raw.setForeignKeyConstraintsEnabled(true)
                    val schema = test.context.assets.open("dev.lumenara.data.LibraryDb/16.json").bufferedReader().use {
                        JSONObject(it.readText()).getJSONObject("database")
                    }
                    val entities = schema.getJSONArray("entities")
                    for (i in 0 until entities.length()) {
                        val entity = entities.getJSONObject(i)
                        fun execute(sql: String) = raw.execSQL(sql.replace("${'$'}{TABLE_NAME}", entity.getString("tableName")))
                        execute(entity.getString("createSql"))
                        val indices = entity.optJSONArray("indices") ?: continue
                        for (j in 0 until indices.length()) execute(indices.getJSONObject(j).getString("createSql"))
                    }
                    val setup = schema.getJSONArray("setupQueries")
                    for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
                    raw.execSQL("INSERT INTO sources VALUES('s','Fixture','sealed',0,1,1)")
                    raw.execSQL("""INSERT INTO items(id,source,title,category,kind,tvgId,encryptedUrl,search,generation,logo,parent)
                        VALUES('logical','s','Fixture','News','LIVE','channel','sealed','fixture',1,'','')""")
                    raw.execSQL("INSERT INTO marks VALUES('logical',1,1,400,1000,10)")
                    raw.execSQL("INSERT INTO collections VALUES('logical','Saved')")
                    raw.execSQL("INSERT INTO feeds VALUES('feed','s','sealed')")
                    raw.execSQL("INSERT INTO mappings VALUES('logical','feed','channel')")
                    raw.execSQL("INSERT INTO item_redirects VALUES('previous','logical')")
                    raw.version = 16
                    // The production Migration executes against real SQLite with FK enforcement.
                    // Deliberately omit setTransactionSuccessful, as an interrupted schema open does.
                    raw.beginTransaction()
                    try { LibraryDb.MIGRATION_16_17.migrate(adapter(raw)) }
                    finally { raw.endTransaction() }
                    raw.rawQuery("SELECT name FROM sqlite_master WHERE name='content_identity'", null).use { assertFalse(it.moveToFirst()) }
                    raw.rawQuery("SELECT position FROM marks WHERE id='logical'", null).use {
                        assertTrue(it.moveToFirst()); assertEquals(400, it.getInt(0))
                    }
                    raw.rawQuery("PRAGMA foreign_key_check", null).use { assertFalse(it.moveToFirst()) }
                }
                val db = Room.databaseBuilder(context, LibraryDb::class.java, name)
                    .addMigrations(LibraryDb.MIGRATION_16_17).build()
                try {
                    assertEquals(Mark("logical", true, true, 400, 1000, 10), db.library().mark("logical"))
                    assertEquals(17, db.openHelper.readableDatabase.version)
                    LibraryDb.MIGRATION_16_17.migrate(db.openHelper.writableDatabase)
                    assertEquals("logical", db.library().redirectedId("previous"))
                    db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                } finally { db.close() }
            } finally { context.deleteDatabase(name) }
        }
    }

    /** No mock SQL engine: adapt only the overloads used by the production migration. */
    private fun adapter(raw: SQLiteDatabase): SupportSQLiteDatabase = Proxy.newProxyInstance(
        SupportSQLiteDatabase::class.java.classLoader, arrayOf(SupportSQLiteDatabase::class.java),
    ) { _, method, args ->
        when (method.name) {
            "query" -> {
                val values = (args?.getOrNull(1) as? Array<*>)?.map { it.toString() }?.toTypedArray()
                raw.rawQuery(args!![0] as String, values)
            }
            "execSQL" -> {
                if (args!!.size == 1) raw.execSQL(args[0] as String)
                else raw.execSQL(args[0] as String, args[1] as Array<*>)
                null
            }
            "inTransaction" -> raw.inTransaction()
            else -> error("Unexpected migration call: ${method.name}")
        }
    } as SupportSQLiteDatabase
}
