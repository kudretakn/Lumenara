package dev.lumenara.tv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class S5ArtworkAddressesTest {
    @Test fun duplicateNavAndShelfAddressesShareOneBoundedLookup() = runTest {
        val cache = S5ArtworkAddresses()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        var active = 0
        var peak = 0
        suspend fun decrypt(): String {
            calls++
            active++
            peak = maxOf(peak, active)
            release.await()
            active--
            return "address"
        }
        val nav = async { cache.resolve("wide", ::decrypt) }
        val shelf = async { cache.resolve("wide", ::decrypt) }
        val channel = async { cache.resolve("logo", ::decrypt) }
        runCurrent()
        assertEquals(1, calls)
        release.complete(Unit)
        assertEquals(listOf("address", "address", "address"), listOf(nav.await(), shelf.await(), channel.await()))
        assertEquals(2, calls)
        assertEquals(1, peak)
    }

    @Test fun emptyAndMissingAddressesDoNotRepeatWorkAndLruIsBounded() = runTest {
        val cache = S5ArtworkAddresses(2)
        var calls = 0
        suspend fun missing(): String? { calls++; return null }
        assertNull(cache.resolve("", ::missing))
        repeat(2) { assertNull(cache.resolve("missing", ::missing)) }
        assertEquals(1, calls)
        cache.resolve("second") { "two" }
        cache.resolve("missing") { fail("Must use cached missing result"); null }
        cache.resolve("third") { "three" }
        assertEquals("new", cache.resolve("second") { "new" })
    }

    @Test fun changedCiphertextNeverReusesOldAddressAndFailuresRemainRetryable() = runTest {
        val cache = S5ArtworkAddresses()
        assertEquals("old", cache.resolve("old-cipher") { "old" })
        assertEquals("new", cache.resolve("new-cipher") { "new" })
        for (failure in listOf(IllegalStateException("failure"), CancellationException("cancelled"))) {
            try {
                cache.resolve("retry") { throw failure }
                fail("Failure must propagate")
            } catch (actual: Exception) { assertSame(failure, actual) }
        }
        assertEquals("recovered", cache.resolve("retry") { "recovered" })
    }

    @Test fun cancellingHiddenSurfaceReleasesLaneWithoutCachingItsResult() = runTest {
        val cache = S5ArtworkAddresses()
        val started = CompletableDeferred<Unit>()
        val pending = async {
            cache.resolve("hidden") { started.complete(Unit); CompletableDeferred<String>().await() }
        }
        started.await()
        pending.cancel()
        pending.join()
        assertEquals("visible", cache.resolve("visible") { "visible" })
        assertEquals("fresh", cache.resolve("hidden") { "fresh" })
    }
}
