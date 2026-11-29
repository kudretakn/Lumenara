package dev.lumenara.tv

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import dev.lumenara.design.LumenType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class S4StartupFontsTest {
    @Test fun preloadsOnlySharedHubFacesOneAtATime() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<FontFamily>()
        val preload = async(start = CoroutineStart.UNDISPATCHED) {
            s4PreloadStartupFonts { family ->
                calls += family
                if (calls.size == 1) {
                    entered.complete(Unit)
                    release.await()
                }
            }
        }
        entered.await()
        assertEquals("A pending weight must not fan out into the other weights", 1, calls.size)
        release.complete(Unit)
        preload.await()
        val faces = calls.map { (it as FontListFontFamily).fonts.single() }
        assertEquals(listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold), faces.map { it.weight })
        assertEquals(3, faces.size)
        val inter = LumenType.inter as FontListFontFamily
        faces.forEach { face ->
            assertSame("Preload must populate the UI descriptor's cache entry", inter.fonts.single { it.weight == face.weight }, face)
            assertEquals(FontLoadingStrategy.Async, face.loadingStrategy)
            assertEquals(FontStyle.Normal, face.style)
        }
        assertEquals("Bold must remain available on demand", 1, inter.fonts.count { it.weight == FontWeight.Bold })
    }

    @Test fun aFailedOptionalPreloadDoesNotPreventOtherWeights() = runBlocking {
        var calls = 0
        s4PreloadStartupFonts {
            calls++
            if (calls == 1) throw IllegalStateException("Unavailable fixture face")
        }
        assertEquals(3, calls)
    }

    @Test fun cancellationStopsPreloadBeforeAnyOtherWeight() = runBlocking {
        var calls = 0
        val cancelled = CancellationException("fixture")
        try {
            s4PreloadStartupFonts {
                calls++
                throw cancelled
            }
            fail("Cancellation must propagate")
        } catch (actual: CancellationException) { assertSame(cancelled, actual) }
        assertEquals(1, calls)
    }
}
