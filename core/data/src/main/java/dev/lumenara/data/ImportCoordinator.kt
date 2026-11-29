package dev.lumenara.data

import dev.lumenara.catalog.contentKey
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Conditional fetch policy and source requests; every production body uses the Vault spool. */
internal class ImportCoordinator(
    private val cache: File,
    private val db: LibraryDb,
    private val vault: Vault,
    private val preferences: Preferences,
    private val imports: SourceImports,
    private val userState: UserStateCarry,
    private val catalogImporter: CatalogImporter,
    private val spool: EncryptedSpool,
) {
    private val library = db.library()
    suspend fun add(name: String, spec: SourceSpec, progress: ImportProgress? = null) =
        withContext(Dispatchers.IO) {
            val id = UUID.randomUUID().toString()
            // Cleanup runs under the same lock, including cancellation after the DB commit.
            imports.run(progress, onFailure = { userState.removeUnlocked(id); wp23CollectGenerations(db) }) {
                val resolved = resolveSource(spec, progress)
                val source = Source(id, sourceName(name, resolved), vault.encrypt(resolved.encode()), resolved.allowHttp, 0, 0)
                import(source, resolved, progress = progress)
            }
        }

    suspend fun probeAccount(spec: SourceSpec, progress: ImportProgress? = null): XtreamAccount? =
        imports.run(progress) { probeSourceAccount(spec, currentCoroutineContext()[ImportCalls]) }

    suspend fun refresh(id: String, progress: ImportProgress? = null) =
        withContext(Dispatchers.IO) {
            imports.run(progress) {
                val source = library.source(id) ?: return@run
                try { import(source, SourceSpec.decode(vault.decrypt(source.endpoint)), progress = progress) }
                finally {
                    // A failed refresh still has useful evidence (expired/banned/full account).
                    currentCoroutineContext()[ImportCalls]?.latestAccount?.let { persistAccount(id, it) }
                }
            }
        }

    private fun sourceName(name: String, spec: SourceSpec) = name.trim().ifEmpty {
        if (spec.address.startsWith("content://")) "IPTV listem" else SourceAddress.parse(spec.address).host
    }

    private suspend fun resolveSource(spec: SourceSpec, progress: ImportProgress?): SourceSpec {
        val resolved = detectSource(spec, currentCoroutineContext()[ImportCalls], progress, cache, spool)
        currentCoroutineContext().ensureActive()
        return resolved
    }

    suspend fun sourceSpec(id: String): SourceSpec = withContext(Dispatchers.IO) {
        wp16Operation(Wp16Stage.CARRY) { SourceSpec.decode(vault.decrypt(checkNotNull(library.source(id)).endpoint)) }
    }

    suspend fun editSource(id: String, name: String, spec: SourceSpec, progress: ImportProgress? = null) = withContext(Dispatchers.IO) {
        imports.run(progress) {
            val old = library.source(id) ?: throw SourceFailure("Kaynak bulunamadı.")
            val resolved = resolveSource(spec, progress)
            import(old.copy(name = sourceName(name, resolved), endpoint = vault.encrypt(resolved.encode()), allowHttp = resolved.allowHttp), resolved,
                force = sourceSpec(id) != resolved, progress = progress)
        }
    }

    private suspend fun import(source: Source, storedSpec: SourceSpec, updatePreferences: Boolean = true, force: Boolean = false,
        progress: ImportProgress? = null) {
        val spec = storedSpec.copy(allowHttp = true)
        val token = maxOf(System.currentTimeMillis(), source.refreshed + 1)
        val key = "source_${source.id}"
        val identity = contentKey("catalog", spec.encode())
        // Pending restore episodes may not exist in Room yet. Reparse even an unchanged
        // top-level catalog so their parents can be prepared and their state retried.
        val pendingRestore = updatePreferences && preferences.wp12PendingRestores().any { pending ->
            pending.data.sources.any { saved -> pending.sources[saved.id] == source.id &&
                saved.spec.address == spec.address && saved.spec.user == spec.user }
        }
        val previous = if (source.refreshed > 0 && !force && !pendingRestore &&
            preferences.text("catalog_identity_${source.id}").first() == identity) preferences.fetchState(key) else FetchState()
        val job = currentCoroutineContext()
        val xtream = if (spec.user.isNotEmpty()) Xtream(spec, job[ImportCalls], spool) else null
        var downloaded: Download? = null
        var snapshot: Xtream.Snapshot? = null
        try {
            if (xtream != null) snapshot = xtream.prepare(cache, previous,
                progress = { progress?.report(it) }) { job.ensureActive() }
            else if (!spec.address.startsWith("content://"))
                downloaded = job[ImportCalls]?.takePrefetched() ?: Transport.download(spec.address, spec.allowHttp, cache, previous,
                    checkActive = { job.ensureActive() }, calls = job[ImportCalls],
                    progress = { progress?.report("Liste indiriliyor · ${it / (1024 * 1024)} MB") }, spool = spool)
            job.ensureActive()
            val body = downloaded
            val catalog = snapshot
            val state = catalog?.state ?: body?.state
            val changed = if (body != null) body.importIfChanged {
                catalogImporter.importChanged(source, spec, token, xtream, catalog, body, updatePreferences, progress)
            } else if (catalog?.unchanged != true) {
                catalogImporter.importChanged(source, spec, token, xtream, catalog, body, updatePreferences, progress)
                true
            } else false
            if (!changed) {
                progress?.report("Katalog düzenleniyor…")
                catalogImporter.prepareUnchanged(source, token)
            }
            // Restore publishes all settings in one edit, after every source has imported.
            if (updatePreferences) {
                persistAccount(source.id, catalog?.account?.let(XtreamAccount::parse))
                if (state != null) preferences.setFetchState(key, state)
                preferences.set("catalog_identity_${source.id}", identity)
            }
        } finally {
            snapshot?.close()
            downloaded?.close()
        }
    }

    private suspend fun persistAccount(id: String, account: XtreamAccount?) {
        preferences.set("account_$id", account?.encode().orEmpty())
        preferences.set("provider_$id", account?.maxConnections?.takeIf { it > 0 }?.toString().orEmpty())
    }

}
