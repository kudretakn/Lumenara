package dev.lumenara.tv

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.design.LumenType
import dev.lumenara.design.R as DesignR
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Short native-font correctness check. Cold-process timing/DPAD geometry need lead traces. */
@RunWith(AndroidJUnit4::class)
class S4FontLoadingTest {
    @Test fun allFourFacesKeepInterMetricsAndTurkishGlyphsAfterPreload() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val resolver = createFontFamilyResolver(context)
        val faces = listOf(
            FontWeight.Normal to DesignR.font.inter_regular,
            FontWeight.Medium to DesignR.font.inter_medium,
            FontWeight.SemiBold to DesignR.font.inter_semibold,
            FontWeight.Bold to DesignR.font.inter_bold,
        )
        s4PreloadStartupFonts(context)
        // Include the demand-loaded face without changing the startup preload set.
        withContext(Dispatchers.IO) { resolver.preload(LumenType.inter) }
        for ((weight, resource) in faces) {
            val expected = withContext(Dispatchers.IO) { context.resources.getFont(resource) }
            var resolution: Result<Pair<Any, Any>>? = null
            instrumentation.runOnMainSync {
                resolution = runCatching {
                    resolver.resolve(LumenType.inter, weight, FontStyle.Normal, FontSynthesis.None).value to
                        resolver.resolve(LumenType.inter, weight, FontStyle.Normal, FontSynthesis.None).value
                }
            }
            // Fail on the instrumentation thread; all Compose State reads above stay on Main.
            val (first, second) = checkNotNull(resolution).getOrThrow()
            val resolved = first as Typeface
            val actualPaint = Paint().apply { typeface = resolved; textSize = 32f }
            val expectedPaint = Paint().apply { typeface = expected; textSize = 32f }
            val title = "İstanbul Iğdır Şişli Çeşme Öğle Üsküdar"
            assertEquals("Bundled Inter metrics must match at $weight", expectedPaint.measureText(title), actualPaint.measureText(title), 0.01f)
            for (glyph in "ĞğİıŞşÇçÖöÜü") {
                assertTrue("Missing Turkish glyph $glyph at $weight", actualPaint.hasGlyph(glyph.toString()))
            }
            assertTrue("An emoji title must remain measurable", actualPaint.measureText("TV 📺 🎬") > 0f)
            assertSame(resolved, second)
        }
    }
}
