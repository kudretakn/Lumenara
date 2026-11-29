@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package dev.lumenara.tv

import android.net.Uri
import coil.ImageLoader
import coil.disk.DiskCache
import coil.fetch.Fetcher
import coil.fetch.FetchResult
import coil.request.CachePolicy
import coil.request.Options

/** Runs on Coil's fetch dispatcher, after the size-aware memory lookup and before any decode.
 * Keep the interceptor's post-result check as a defence for loaders without this factory.
 */
internal class S5ArtworkRetention(
    private val disk: DiskCache,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Fetcher.Factory<Uri> {
    override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
        if (data.scheme != "http" && data.scheme != "https") return null
        return object : Fetcher {
            override suspend fun fetch(): FetchResult? {
                val key = options.diskCacheKey ?: data.toString()
                val expired = options.diskCachePolicy.readEnabled && disk.openSnapshot(key)?.use {
                    nowMillis() - it.data.toFile().lastModified() > S5_ARTWORK_WEEK_MS
                } == true
                val fetchOptions = if (expired) {
                    // Even if another reader holds the entry open, never decode expired bytes.
                    disk.remove(key)
                    options.copy(diskCachePolicy = if (options.diskCachePolicy.writeEnabled)
                        CachePolicy.WRITE_ONLY else CachePolicy.DISABLED)
                } else options
                val factories = imageLoader.components.fetcherFactories
                val index = factories.indexOfFirst { it.first === this@S5ArtworkRetention }
                check(index >= 0) { "Artwork retention factory missing" }
                val delegate = checkNotNull(imageLoader.components.newFetcher(data, fetchOptions, imageLoader, index + 1))
                return delegate.first.fetch()
            }
        }
    }
}

internal const val S5_ARTWORK_WEEK_MS = 7L * 24 * 60 * 60 * 1000
// Preserve Coil 2.7's default until the same retained-cache TV workload compares 1/2/4.
internal const val S5_ARTWORK_BITMAP_PARALLELISM = 4
