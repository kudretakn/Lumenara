@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package dev.lumenara.tv

import android.os.SystemClock
import coil.EventListener
import coil.decode.DataSource
import coil.decode.DecodeResult
import coil.decode.Decoder
import coil.network.HttpException
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.Options
import coil.request.SuccessResult
import java.io.IOException
import java.util.concurrent.CancellationException

internal enum class S10ArtworkCategory(val label: String) {
    ADDRESS_MISSING("address-missing"), DISK("disk"), MEMORY("memory"), NETWORK("network"),
    DECODE_ERROR("decode-error"), HTTP_ERROR("http-error"), IO_ERROR("io-error"), CANCELLED("cancelled"),
}

internal enum class S10HttpClass(val label: String) { CLIENT("4xx"), SERVER("5xx") }

internal data class S10ArtworkOutcome(val category: S10ArtworkCategory, val httpClass: S10HttpClass? = null) {
    fun fields(durationMs: Long): String = "category=${category.label} ms=${durationMs.coerceAtLeast(0)}" +
        (httpClass?.let { " http_class=${it.label}" } ?: "")
}

internal fun s10ArtworkSuccess(source: DataSource): S10ArtworkOutcome = S10ArtworkOutcome(when (source) {
    DataSource.DISK -> S10ArtworkCategory.DISK
    DataSource.NETWORK -> S10ArtworkCategory.NETWORK
    DataSource.MEMORY, DataSource.MEMORY_CACHE -> S10ArtworkCategory.MEMORY
})

internal fun s10ArtworkFailure(error: Throwable, decoding: Boolean): S10ArtworkOutcome {
    // Inspect types/codes only, including wrappers. Never format a Throwable or its message.
    val causes = generateSequence(error) { it.cause }.take(16).toList()
    if (causes.any { it is CancellationException }) return S10ArtworkOutcome(S10ArtworkCategory.CANCELLED)
    val http = causes.filterIsInstance<HttpException>().firstOrNull()
    if (http != null) return S10ArtworkOutcome(S10ArtworkCategory.HTTP_ERROR, when (http.response.code) {
        in 400..499 -> S10HttpClass.CLIENT
        in 500..599 -> S10HttpClass.SERVER
        else -> null
    })
    return S10ArtworkOutcome(when {
        decoding -> S10ArtworkCategory.DECODE_ERROR
        causes.any { it is IOException } -> S10ArtworkCategory.IO_ERROR
        else -> S10ArtworkCategory.DECODE_ERROR
    })
}

/** Once per surface/request lifetime, including cancel. No content data enters the formatter. */
internal class S10ArtworkTrace(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val emit: (String) -> Unit = { Perf.s1Event("s10_artwork_outcome", it) },
) : ImageRequest.Listener {
    private var started: Long? = null
    private var finished = false
    @Volatile var decoding = false

    @Synchronized fun start() { if (started == null) started = clock() }
    @Synchronized fun complete(outcome: S10ArtworkOutcome) {
        if (finished) return
        finished = true
        emit(outcome.fields(started?.let { clock() - it } ?: 0))
    }
    override fun onStart(request: ImageRequest) = start()
    override fun onSuccess(request: ImageRequest, result: SuccessResult) = complete(s10ArtworkSuccess(result.dataSource))
    override fun onError(request: ImageRequest, result: ErrorResult) = complete(s10ArtworkFailure(result.throwable, decoding))
    override fun onCancel(request: ImageRequest) = complete(S10ArtworkOutcome(S10ArtworkCategory.CANCELLED))
}

internal fun s10MissingArtwork() = S10ArtworkTrace().complete(S10ArtworkOutcome(S10ArtworkCategory.ADDRESS_MISSING))

/** Preserve S1's whole-loader counters. Only tagged UI requests receive S10 decode tracking.
 * Speculative prefetch is deliberately untagged and produces no S10 surface outcome.
 */
internal object S10ArtworkEvents : EventListener.Factory {
    override fun create(request: ImageRequest): EventListener {
        val startup = S1StartupArtwork.create(request)
        val trace = request.tags.tag(S10ArtworkTrace::class.java) ?: return startup
        return object : EventListener by startup {
            override fun decodeStart(request: ImageRequest, decoder: Decoder, options: Options) {
                trace.decoding = true
                startup.decodeStart(request, decoder, options)
            }
            override fun decodeEnd(request: ImageRequest, decoder: Decoder, options: Options, result: DecodeResult?) {
                trace.decoding = false
                startup.decodeEnd(request, decoder, options, result)
            }
        }
    }
}
