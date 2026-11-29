package dev.lumenara.tv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class S36ArtworkTimingTest {
    @Test fun addressesAndErrorsNeverEnterLabels() = runTest {
        val events = mutableListOf<Pair<String, Long>>()
        var now = 10L
        val image = Wp05HubImage("https://private.example/secret", "backdrop")
        assertSame(image, s36ResolveArtwork(S36ArtworkSurface.RESUME, { now }, { label, ms -> events += label to ms }) {
            now = 35L
            image
        })
        assertEquals(listOf("s36_artwork_resume_address_ready" to 25L), events)
    }

    @Test fun missingAndFailedResolutionRemainDistinct() = runTest {
        val events = mutableListOf<String>()
        val emit: (String, Long) -> Unit = { label, _ -> events += label }
        s36ResolveArtwork(S36ArtworkSurface.CHANNEL, { 0L }, emit) { Wp05HubImage(null) }
        s36ResolveArtwork(S36ArtworkSurface.CHANNEL, { 0L }, emit) { Wp05HubImage("  ") }
        val failure = IllegalStateException("private title and address")
        try {
            s36ResolveArtwork(S36ArtworkSurface.CHANNEL, { 0L }, emit) { throw failure }
            fail("Resolution failure must propagate")
        } catch (actual: IllegalStateException) {
            assertSame(failure, actual)
        }
        assertEquals(listOf("s36_artwork_channel_address_missing", "s36_artwork_channel_address_missing",
            "s36_artwork_channel_address_error"), events)
    }

    @Test fun cancellationDoesNotBecomeTerminalFallback() = runTest {
        val events = mutableListOf<String>()
        val cancelled = CancellationException("private address")
        try {
            s36ResolveArtwork(S36ArtworkSurface.NAVIGATION, { 0L }, { label, _ -> events += label }) {
                throw cancelled
            }
            fail("Cancellation must propagate")
        } catch (actual: CancellationException) {
            assertSame(cancelled, actual)
        }
        assertEquals(listOf("s36_artwork_navigation_address_cancelled"), events)
    }

    @Test fun overlappingResolversHaveIndependentClocks() = runTest {
        var now = 10L
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<Pair<String, Long>>()
        val emit: (String, Long) -> Unit = { label, ms -> events += label to ms }
        val first = async {
            s36ResolveArtwork(S36ArtworkSurface.RESUME, { now }, emit) {
                entered.complete(Unit)
                release.await()
                Wp05HubImage(null)
            }
        }
        entered.await()
        now = 20L
        s36ResolveArtwork(S36ArtworkSurface.RESUME, { now }, emit) {
            now = 25L
            Wp05HubImage(null)
        }
        now = 40L
        release.complete(Unit)
        first.await()
        assertEquals(listOf("s36_artwork_resume_address_missing" to 5L,
            "s36_artwork_resume_address_missing" to 30L), events)
    }
}
