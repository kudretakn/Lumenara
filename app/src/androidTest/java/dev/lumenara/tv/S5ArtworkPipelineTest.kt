@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package dev.lumenara.tv

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import coil.EventListener
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.Decoder
import coil.decode.SvgDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.Options
import coil.request.SuccessResult
import dev.lumenara.data.Transport
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Local HTTP only; bounded fixtures for mechanism/correctness, never an A53 speed prediction. */
class S5ArtworkPipelineTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun diskHitAndExpiryDecodeOnlyTheBytesThatCanBeDisplayed() = runBlocking {
        withFixture { fixture ->
            val request = artworkRequest(context, fixture.server.url("/retained").toString(), true, 96, 54)
            fixture.server.enqueue(image(png(android.graphics.Color.RED)))
            assertEquals(DataSource.NETWORK, (fixture.loader.execute(request) as SuccessResult).dataSource)
            assertEquals(DataSource.MEMORY_CACHE, (fixture.loader.execute(request) as SuccessResult).dataSource)
            assertEquals(1, fixture.decodes.get())
            fixture.loader.memoryCache?.clear()
            assertEquals(DataSource.DISK, (fixture.loader.execute(request) as SuccessResult).dataSource)
            assertEquals(2, fixture.decodes.get())
            fixture.clock += S5_ARTWORK_WEEK_MS + 60_000
            fixture.loader.memoryCache?.clear()
            fixture.server.enqueue(image(png(android.graphics.Color.BLUE)))
            val renewed = fixture.loader.execute(request) as SuccessResult
            assertEquals(DataSource.NETWORK, renewed.dataSource)
            assertEquals("An expired disk image must not be decoded before replacement", 3, fixture.decodes.get())
            assertEquals(android.graphics.Color.BLUE, (renewed.drawable as BitmapDrawable).bitmap.getPixel(0, 0))
            assertEquals(2, fixture.server.requestCount)

            fixture.clock += S5_ARTWORK_WEEK_MS + 60_000
            fixture.loader.memoryCache?.clear()
            fixture.server.enqueue(MockResponse().setResponseCode(404))
            assertTrue(fixture.loader.execute(request) is ErrorResult)
            assertTrue(fixture.loader.execute(request) is ErrorResult)
            assertEquals(3, fixture.decodes.get())
            assertEquals(3, fixture.server.requestCount)
        }
    }

    @Test fun legacyPermissionKeysStaySeparateWhileProviderHttpIsAutomatic() = runBlocking {
        withFixture { fixture ->
            val address = fixture.server.url("/permission").toString()
            fixture.server.enqueue(image(png(android.graphics.Color.RED)))
            val permitted = artworkRequest(context, address, true, 96, 54)
            val legacyFalse = artworkRequest(context, address, false, 96, 54)
            assertNotEquals(permitted.diskCacheKey, legacyFalse.diskCacheKey)
            assertNotEquals(permitted.memoryCacheKey, legacyFalse.memoryCacheKey)
            assertEquals(DataSource.NETWORK, (fixture.loader.execute(permitted) as SuccessResult).dataSource)
            // Q8 makes HTTP automatic for provider hosts even with an old false flag.
            // Different bytes prove neither memory nor disk crosses the legacy partitions.
            fixture.server.enqueue(image(png(android.graphics.Color.BLUE)))
            val loaded = fixture.loader.execute(legacyFalse) as SuccessResult
            assertEquals(DataSource.NETWORK, loaded.dataSource)
            assertEquals(android.graphics.Color.BLUE, (loaded.drawable as BitmapDrawable).bitmap.getPixel(0, 0))
            assertEquals(DataSource.MEMORY_CACHE, (fixture.loader.execute(legacyFalse) as SuccessResult).dataSource)
            fixture.loader.memoryCache?.clear()
            val retained = fixture.loader.execute(legacyFalse) as SuccessResult
            assertEquals(DataSource.DISK, retained.dataSource)
            assertEquals(android.graphics.Color.BLUE, (retained.drawable as BitmapDrawable).bitmap.getPixel(0, 0))
            val original = fixture.loader.execute(permitted) as SuccessResult
            assertEquals(DataSource.DISK, original.dataSource)
            assertEquals(android.graphics.Color.RED, (original.drawable as BitmapDrawable).bitmap.getPixel(0, 0))
            assertEquals(2, fixture.server.requestCount)
            for (flag in listOf(false, true)) {
                assertTrue(fixture.loader.execute(artworkRequest(context,
                    "http://image.tmdb.org/t/p/original/blocked.png", flag, 96, 54)) is ErrorResult)
            }
        }
    }

    @Test fun svgAndLargeProviderUseTargetSizesAndLargerRequestsRejectSmallMemoryEntries() = runBlocking {
        withFixture { fixture ->
            fixture.server.enqueue(MockResponse().setHeader("Content-Type", "image/svg+xml").setBody(
                """<svg xmlns="http://www.w3.org/2000/svg" width="2048" height="1152"><rect width="2048" height="1152" fill="red"/></svg>"""))
            val svg = artworkRequest(context, fixture.server.url("/logo.svg").toString(), true, 140, 79)
            assertEquals(coil.size.Size(140, 79), svg.sizeResolver.size())
            assertTrue(fixture.loader.execute(svg) is SuccessResult)
            fixture.server.enqueue(image(largeJpeg(), "image/jpeg"))
            val address = fixture.server.url("/provider").toString()
            val small = fixture.loader.execute(artworkRequest(context, address, true, 64, 36)) as SuccessResult
            val large = fixture.loader.execute(artworkRequest(context, address, true, 320, 180)) as SuccessResult
            assertNotEquals(DataSource.MEMORY_CACHE, large.dataSource)
            assertEquals(DataSource.DISK, large.dataSource)
            assertTrue(large.drawable.intrinsicWidth >= 320)
            assertTrue(large.drawable.intrinsicWidth > small.drawable.intrinsicWidth)
            assertTrue(large.drawable.intrinsicWidth < 2048)
            assertEquals(2, fixture.server.requestCount)
        }
    }

    @Test fun compareOneTwoFourBitmapDecodersOnBoundedHubShapedRetainedDiskBurst() = runBlocking {
        val body = largeJpeg()
        for (parallelism in listOf(1, 2, 4)) withFixture(parallelism) { fixture ->
            // Three navigation backdrops, three resume tiles, two channel logos. Fixture
            // preparation is excluded. Lead must repeat with the actual retained TV workload.
            val sizes = List(3) { 216 to 100 } + List(3) { 180 to 101 } + List(2) { 105 to 59 }
            val requests = sizes.mapIndexed { index, (width, height) ->
                fixture.server.enqueue(image(body, "image/jpeg"))
                artworkRequest(context, fixture.server.url("/image-$index").toString(), true, width, height,
                    if (index < 6) "backdrop" else "poster")
            }
            requests.forEach { assertTrue(fixture.loader.execute(it) is SuccessResult) }
            fixture.loader.memoryCache?.clear()
            val decodesBefore = fixture.decodes.get()
            val cpuBefore = Process.getElapsedCpuTime()
            val wallBefore = SystemClock.elapsedRealtime()
            val results = withTimeout(10_000) { coroutineScope {
                requests.map { request -> async { fixture.loader.execute(request) } }.awaitAll()
            } }
            val wall = SystemClock.elapsedRealtime() - wallBefore
            val cpu = Process.getElapsedCpuTime() - cpuBefore
            assertTrue(results.all { it is SuccessResult && it.dataSource == DataSource.DISK })
            assertEquals(8, fixture.decodes.get() - decodesBefore)
            assertEquals(8, fixture.server.requestCount)
            Log.i("LumenaraPerf", "s5_decoder_fixture parallelism=$parallelism images=8 disk=8 network=0 " +
                "wall_ms=$wall process_cpu_delta_ms=$cpu scope=fixture_not_cpu15")
        }
    }

    private class Fixture(val loader: ImageLoader, val server: MockWebServer, val decodes: AtomicInteger,
        var clock: Long = System.currentTimeMillis())

    private suspend fun withFixture(parallelism: Int = S5_ARTWORK_BITMAP_PARALLELISM,
        block: suspend (Fixture) -> Unit) {
        val directory = File(context.cacheDir, "s5-artwork-${System.nanoTime()}")
        val disk = DiskCache.Builder().directory(directory).maxSizeBytes(8L * 1024 * 1024).build()
        val memory = MemoryCache.Builder(context).maxSizeBytes(4 * 1024 * 1024).build()
        val decodes = AtomicInteger()
        var fixture: Fixture? = null
        val clock = { fixture?.clock ?: System.currentTimeMillis() }
        val loader = ImageLoader.Builder(context).okHttpClient(Transport.imageClient())
            .diskCache(disk).memoryCache(memory).respectCacheHeaders(false).allowHardware(false)
            .bitmapFactoryMaxParallelism(parallelism)
            .eventListener(object : EventListener {
                override fun decodeStart(request: ImageRequest, decoder: Decoder, options: Options) { decodes.incrementAndGet() }
            })
            .components {
                add(ArtworkInterceptor(disk, memory, clock))
                add(S5ArtworkRetention(disk, clock))
                add(SvgDecoder.Factory())
            }.build()
        try {
            MockWebServer().use { server ->
                server.start()
                val ready = Fixture(loader, server, decodes)
                fixture = ready
                withTimeout(15_000) { block(ready) }
            }
        } finally {
            loader.shutdown()
            directory.deleteRecursively()
        }
    }

    private fun image(bytes: ByteArray, mime: String = "image/png") = MockResponse()
        .setHeader("Content-Type", mime).setHeader("Cache-Control", "no-cache, no-store")
        .setBody(Buffer().write(bytes))

    private fun png(color: Int) = bitmap(96, 54, color, Bitmap.CompressFormat.PNG)
    private fun largeJpeg() = bitmap(2048, 1152, android.graphics.Color.RED, Bitmap.CompressFormat.JPEG)
    private fun bitmap(width: Int, height: Int, color: Int, format: Bitmap.CompressFormat): ByteArray =
        ByteArrayOutputStream().also { output ->
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).let {
                it.eraseColor(color)
                it.compress(format, 90, output)
                it.recycle()
            }
        }.toByteArray()
}
