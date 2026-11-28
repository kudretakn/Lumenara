@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package dev.lumenara.tv

import android.os.Process
import android.os.SystemClock
import coil.EventListener
import coil.decode.DataSource
import coil.decode.DecodeResult
import coil.decode.Decoder
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.Options
import coil.request.SuccessResult

/** Whole-loader startup aggregate, including prefetch. Not a count of visible Hub surfaces. */
internal class S1ArtworkStats {
    private var closed = false
    private var started = 0
    private var memoryCache = 0
    private var memory = 0
    private var disk = 0
    private var network = 0
    private var error = 0
    private var cancelled = 0
    private var decodeStarted = 0
    private var decodeEnded = 0
    private var decoded = 0
    private var decodeWallNs = 0L
    private var decodeMaxNs = 0L
    private var maxWidth = 0
    private var maxHeight = 0
    @Synchronized fun start(): Boolean {
        if (closed) return false
        started++
        return true
    }
    @Synchronized fun outcome(source: DataSource?, cancel: Boolean = false) {
        if (closed) return
        when {
            cancel -> cancelled++
            source == DataSource.MEMORY_CACHE -> memoryCache++
            source == DataSource.MEMORY -> memory++
            source == DataSource.DISK -> disk++
            source == DataSource.NETWORK -> network++
            else -> error++
        }
    }
    @Synchronized fun decodeStart() { if (!closed) decodeStarted++ }
    @Synchronized fun decodeEnd(wallNs: Long, width: Int, height: Int, produced: Boolean = true) {
        if (closed) return
        decodeEnded++
        if (produced) decoded++
        decodeWallNs += wallNs
        decodeMaxNs = maxOf(decodeMaxNs, wallNs)
        maxWidth = maxOf(maxWidth, width)
        maxHeight = maxOf(maxHeight, height)
    }
    @Synchronized fun finish(): String? {
        if (closed) return null
        closed = true
        return "started=$started memory_cache=$memoryCache memory=$memory disk=$disk network=$network " +
            "error=$error cancelled=$cancelled pending=${started - memoryCache - memory - disk - network - error - cancelled} " +
            "decode_started=$decodeStarted decode_ended=$decodeEnded decoded=$decoded decode_wall_ns=$decodeWallNs " +
            "decode_max_ns=$decodeMaxNs max_width_px=$maxWidth max_height_px=$maxHeight"
    }
}

/** Fixed counters only; no request keys, URLs, exceptions, titles or per-image logging. */
internal object S1StartupArtwork : EventListener.Factory {
    private val stats = S1ArtworkStats()
    override fun create(request: ImageRequest): EventListener {
        if (SystemClock.uptimeMillis() - Process.getStartUptimeMillis() > 15_000 || !stats.start()) {
            return EventListener.NONE
        }
        return object : EventListener {
            private var decodeStartNs = 0L
            override fun decodeStart(request: ImageRequest, decoder: Decoder, options: Options) {
                decodeStartNs = System.nanoTime()
                stats.decodeStart()
            }
            override fun decodeEnd(request: ImageRequest, decoder: Decoder, options: Options, result: DecodeResult?) {
                if (decodeStartNs != 0L) stats.decodeEnd(System.nanoTime() - decodeStartNs,
                    result?.drawable?.intrinsicWidth?.coerceAtLeast(0) ?: 0,
                    result?.drawable?.intrinsicHeight?.coerceAtLeast(0) ?: 0, produced = result != null)
            }
            override fun onSuccess(request: ImageRequest, result: SuccessResult) = stats.outcome(result.dataSource)
            override fun onError(request: ImageRequest, result: ErrorResult) = stats.outcome(null)
            override fun onCancel(request: ImageRequest) = stats.outcome(null, cancel = true)
        }
    }
    fun finish() { stats.finish()?.let { Perf.s1Event("startup_artwork_summary", it) } }
}
