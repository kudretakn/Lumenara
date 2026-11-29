package dev.lumenara.tv

import android.app.Application
import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.imageLoader
import coil.decode.SvgDecoder
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.lumenara.data.*
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@HiltAndroidApp
class LumenaraApp : Application(), ImageLoaderFactory, androidx.work.Configuration.Provider {
    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val watchNextStarted = java.util.concurrent.atomic.AtomicBoolean()
    private val artworkStarted = java.util.concurrent.atomic.AtomicBoolean()
    private val artworkReady = MutableStateFlow(false)
    @Volatile private var createdImageLoader: ImageLoader? = null
    internal val hubArtworkReady = artworkReady.asStateFlow()

    internal fun prepareHubArtwork() {
        if (artworkStarted.compareAndSet(false, true)) startupScope.launch {
            Perf.mark("startup_image_loader")
            // Home also calls this after the cheap shell. Only loader setup moves earlier;
            // visible HTTP/decode still wait for the populated draw. Never use the import lane.
            Perf.s1Measure("startup_image_loader") { imageLoader }
            Perf.since("startup_image_loader", "startup_image_loader_ready")
            artworkReady.value = true
        }
    }
    override val workManagerConfiguration: androidx.work.Configuration
        get() {
            // A worker-only process has no Activity frame. Preserve publishing after background
            // refreshes too; foreground scheduling first reaches this getter after its draw gate.
            startWatchNext()
            return androidx.work.Configuration.Builder().build()
        }

    internal fun startWatchNext() {
        if (watchNextStarted.compareAndSet(false, true)) startupScope.launch {
            delay(20_000)
            backgroundWork.startup.awaitIdleOrBackground()
            Perf.mark("startup_watch_next")
            WatchNext.get(this@LumenaraApp).start()
            Perf.since("startup_watch_next", "startup_watch_next_started")
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        // This diagnostic begins at Application.onCreate, not process birth. External counters/
        // sched tracing own CPU15 acceptance; a delayed coroutine must never be called CPU15.
        val cpuAtStart = android.os.Process.getElapsedCpuTime()
        val wallAtStart = android.os.SystemClock.elapsedRealtime()
        Perf.mark("startup")
        Perf.mark("startup_first_frame")
        Perf.mark("startup_application")
        super.onCreate()
        androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF)
        Perf.since("startup_application", "startup_application_ready")
        startupScope.launch {
            delay((15_000 - (android.os.SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis())).coerceAtLeast(0))
            S1StartupCpu.sample(S1CpuPhase.OBSERVED_15S)
            S1StartupArtwork.finish()
            delay((15_000 - (android.os.SystemClock.elapsedRealtime() - wallAtStart)).coerceAtLeast(0))
            android.util.Log.i("LumenaraPerf", "startup_cpu_diagnostic " +
                "cpu_ms=${android.os.Process.getElapsedCpuTime() - cpuAtStart} " +
                "window_ms=${android.os.SystemClock.elapsedRealtime() - wallAtStart} " +
                "start_elapsed_ms=$wallAtStart origin=application_on_create")
        }
    }

    @androidx.annotation.OptIn(coil.annotation.ExperimentalCoilApi::class)
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        wp07TrimMemory(level, Repository::readyInstance, Repository::trim) {
            createdImageLoader?.memoryCache?.clear()
        }
    }

    internal fun retryPendingRefresh() {
        startupScope.launch {
            try { Repository.readyInstance()?.retryPendingRefresh() }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { /* Durable intent remains for the next schedule/worker. */ }
        }
    }

    override fun newImageLoader(): ImageLoader {
        val disk = coil.disk.DiskCache.Builder().directory(java.io.File(cacheDir, "images"))
            .maxSizeBytes(256L * 1024 * 1024).build()
        val memory = coil.memory.MemoryCache.Builder(this).maxSizePercent(.15).build()
        return ImageLoader.Builder(this)
            .okHttpClient(Transport.imageClient())
            .diskCache(disk)
            .memoryCache(memory)
            .eventListenerFactory(S10ArtworkEvents)
            .respectCacheHeaders(false)
            .allowRgb565(true)
            .bitmapFactoryMaxParallelism(S5_ARTWORK_BITMAP_PARALLELISM)
            .crossfade(false)
            .components {
                add(ArtworkInterceptor(disk, memory))
                add(S5ArtworkRetention(disk))
                add(SvgDecoder.Factory())
            }
            .build().also { createdImageLoader = it }
    }
}

@Module
@InstallIn(SingletonComponent::class)
object Services {
    @Provides
    @Singleton
    fun repository(@ApplicationContext context: Context): Repository {
        Perf.mark("startup_repository")
        return Repository.get(context).also {
            Perf.since("startup_repository", "startup_repository_ready")
        }
    }

    @Provides
    @Singleton
    fun startup(@ApplicationContext context: Context): StartupCoordinator = Repository.startup(context)

    @Provides
    @Singleton
    fun preferences(@ApplicationContext context: Context) = Preferences(context)
}
