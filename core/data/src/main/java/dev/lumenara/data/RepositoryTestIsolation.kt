package dev.lumenara.data

import android.content.Context
import android.content.ContextWrapper
import androidx.annotation.VisibleForTesting
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext

/** Test-only fresh setup stack. Its API requires no Room or DataStore test dependencies. */
@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
object RepositoryTestIsolation {
    /** Never publishes a process repository; cleanup touches only this invocation's UUID namespace. */
    suspend fun run(context: Context, namePrefix: String,
        block: suspend (Context, Repository, Int) -> Unit): Unit = withContext(Dispatchers.IO) {
        require(namePrefix.matches(Regex("[a-z][a-z0-9-]{0,39}")))
        val base = context.applicationContext
        val namespace = "lumenara-test-$namePrefix-${UUID.randomUUID()}"
        val keyAlias = "lumenara.test.$namespace"
        val root = File(base.cacheDir, namespace)
        val preferenceNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val isolated = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) =
                base.getSharedPreferences("$namespace-$name".also { preferenceNames += it }, mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var db: LibraryDb? = null
        var repo: Repository? = null
        try {
            check(root.mkdirs())
            val store = PreferenceDataStoreFactory.create(scope = scope) {
                File(isolated.filesDir, "test.preferences_pb")
            }
            val database = Room.databaseBuilder(base, LibraryDb::class.java,
                File(root, "library.db").absolutePath).build()
            db = database
            val repository = Repository.isolatedForTesting(isolated, database, store, keyAlias)
            repo = repository
            val schemaVersion = database.openHelper.readableDatabase.query("PRAGMA user_version").use {
                check(it.moveToFirst())
                it.getInt(0)
            }
            block(isolated, repository, schemaVersion)
        } finally {
            withContext(NonCancellable) {
                try {
                    repo?.closeIsolatedForTesting()
                } finally {
                    try {
                        db?.close()
                    } finally {
                        scope.coroutineContext[Job]!!.cancelAndJoin()
                        try {
                            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(keyAlias)
                        } finally {
                            preferenceNames.forEach { base.deleteSharedPreferences(it) }
                            root.deleteRecursively()
                        }
                    }
                }
            }
        }
    }
}
