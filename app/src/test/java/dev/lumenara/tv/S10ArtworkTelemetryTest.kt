package dev.lumenara.tv

import coil.decode.DataSource
import coil.network.HttpException
import java.io.IOException
import java.util.concurrent.CancellationException
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test

class S10ArtworkTelemetryTest {
    @Test fun successfulSourcesUseOnlyClosedCategories() {
        assertEquals(S10ArtworkCategory.DISK, s10ArtworkSuccess(DataSource.DISK).category)
        assertEquals(S10ArtworkCategory.NETWORK, s10ArtworkSuccess(DataSource.NETWORK).category)
        assertEquals(S10ArtworkCategory.MEMORY, s10ArtworkSuccess(DataSource.MEMORY).category)
        assertEquals(S10ArtworkCategory.MEMORY, s10ArtworkSuccess(DataSource.MEMORY_CACHE).category)
    }

    @Test fun missingAndRealFailuresRemainDistinctIncludingDecodeIoAndWrappedCancellation() {
        val secret = "https://private.invalid/title-and-id"
        assertEquals(S10ArtworkCategory.IO_ERROR, s10ArtworkFailure(IOException(secret), false).category)
        assertEquals(S10ArtworkCategory.DECODE_ERROR, s10ArtworkFailure(IOException(secret), true).category)
        assertEquals(S10ArtworkCategory.DECODE_ERROR, s10ArtworkFailure(IllegalStateException(secret), false).category)
        assertEquals(S10ArtworkCategory.CANCELLED,
            s10ArtworkFailure(IOException(secret, CancellationException(secret)), true).category)
        assertEquals("category=address-missing ms=0",
            S10ArtworkOutcome(S10ArtworkCategory.ADDRESS_MISSING).fields(0))
    }

    @Test fun httpFailuresExposeOnlyStatusClassNeverAddressOrMessage() {
        for ((code, statusClass) in listOf(404 to "4xx", 503 to "5xx", 302 to null)) {
            val response = Response.Builder().request(Request.Builder()
                .url("https://private.invalid/secret-title-id").build())
                .protocol(Protocol.HTTP_1_1).code(code).message("private exception message").build()
            val outcome = s10ArtworkFailure(IOException("private wrapper", HttpException(response)), true)
            assertEquals(S10ArtworkCategory.HTTP_ERROR, outcome.category)
            assertEquals("category=http-error ms=12" + (statusClass?.let { " http_class=$it" } ?: ""),
                outcome.fields(12))
        }
    }

    @Test fun eachTraceEmitsOnceWithMonotonicDurationAndNoPayload() {
        var now = 20L
        val events = mutableListOf<String>()
        val trace = S10ArtworkTrace({ now }, events::add)
        trace.start()
        now = 25
        trace.start() // A repeated callback must not reset the start timestamp.
        now = 37
        trace.complete(s10ArtworkSuccess(DataSource.DISK))
        trace.complete(S10ArtworkOutcome(S10ArtworkCategory.CANCELLED))
        assertEquals(listOf("category=disk ms=17"), events)
    }

    @Test fun missingNeedsNoLoaderStartAndClockRegressionCannotProduceNegativeDuration() {
        var now = 20L
        val events = mutableListOf<String>()
        S10ArtworkTrace({ now }, events::add).complete(S10ArtworkOutcome(S10ArtworkCategory.ADDRESS_MISSING))
        val trace = S10ArtworkTrace({ now }, events::add)
        trace.start()
        now = 19
        trace.complete(S10ArtworkOutcome(S10ArtworkCategory.CANCELLED))
        assertEquals(listOf("category=address-missing ms=0", "category=cancelled ms=0"), events)
    }
}
